/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.DispatcherRunLifecycle
import cz.vutbr.fit.interlockSim.DispatcherRunSummaries
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.gui.conflict.ConflictResolutionPanel
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionListenerHub
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictResolver
import cz.vutbr.fit.interlockSim.sim.metrics.MetricGroup
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsCollectionService
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import org.koin.core.scope.Scope
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/**
 * Everything wired to the active run's Koin scope (issues #561, #806, #845, #847, #1328, #930,
 * #1326): the [DispatcherControlPanel] binding, the decision-listener hub and SEMI_AUTO approver,
 * the KPI dashboard's polling lifecycle, the conflict-resolution wiring and the run-record
 * bookkeeping captured at RUNNING and finished at STOPPED.
 *
 * [Frame]'s STOPPED transition calls [detachFromStaleRun] and [finishRun] in its original order;
 * the order is load-bearing (a failure in the safety-motivated detach calls can never skip them,
 * and the Koog agent is released only after persistence), see the comments on [finishRun].
 *
 * **All methods are EDT-only** (the sim-thread side of the wiring pushes through
 * `SwingUtilities`), except where marked.
 */
internal class SimulationRunWiring(
	private val dispatcherControlPanel: DispatcherControlPanel,
	private val dashboardPanel: MetricsDashboardPanel,
	private val conflictResolutionPanel: ConflictResolutionPanel,
	/** Owner for the modal "Why this route?" dialog; today [Frame] itself. */
	private val dialogOwner: Frame?,
	/** The operator display of the run's counted acts and its end (Issue #1622); `null` shows nothing. */
	private val runEndDisplay: RunEndDisplay? = null
) {
	private val logger = KotlinLogging.logger {}

	// Issue #1624: the dispatcher-dock line, refreshed from the run's published values from RUNNING to STOPPED.
	// Issue #1626: each outage of the LLM run's Ollama also lists one WARNING entry in the Warnings tab.
	private val dockRefresher =
		DispatcherDockRefresher(dispatcherControlPanel, onUnreachable = { since -> runEndDisplay?.llmUnreachable(since) })

	// Decision-listener hub wired to the active context's Koin scope (Issue #561, SP2b.6).
	// Held so the STOPPED transition can detach the sink and stop the sim thread from
	// pushing applied decisions into a stale panel.
	private var wiredDecisionHub: DispatchDecisionListenerHub? = null

	// MeasuringPlanAdapter wired to the active context's Koin scope, captured at RUNNING time.
	// Only the shuntingLoopAI example registers one; every other example leaves this null.
	private var wiredMeasuringAdapter: MeasuringPlanAdapter? = null

	// DispatcherRunRecorder wired to the active context's Koin scope, captured at RUNNING time
	// (SP2c.22, Issue #845) so the STOPPED transition calls finish() and logFinalSummary() for
	// the run that just ended. Present for any context that has one scoped (all contexts with
	// the dispatcherAgentModule wired). Null for contexts without the dispatcher module.
	private var wiredRunRecorder: DispatcherRunRecorder? = null

	/**
	 * Koin scope of the run captured at RUNNING, used at STOPPED to persist the run snapshot.
	 *
	 * Captured alongside [wiredRunRecorder] and for the same reason: the current context may have
	 * changed by the time STOPPED fires, and the snapshot must belong to the run that just ended.
	 *
	 * @since Issue #847 round 4 (PR #891 — R4-5)
	 */
	private var wiredRunScope: Scope? = null

	/**
	 * Name handed to the latest start of the run: the example name, or the XML file's
	 * [DispatcherRunSummaries.fileRunName] (Issue #1328). `null` when the caller passed none.
	 * One-shot: RUNNING moves it into [wiredRunName] and clears it. A start that fails before RUNNING
	 * leaves it set; the next start overwrites it first, so a stale name never reaches a run JSON.
	 */
	private var startedRunName: String? = null

	/**
	 * [startedRunName] captured at RUNNING, beside [wiredRunScope] and for the same reason: STOPPED
	 * persists it as the run JSON's `example` for the run that just ended (Issue #1328).
	 */
	private var wiredRunName: String? = null

	/** Stages the name the next run shall record (example name or XML file's name, Issue #1328). */
	fun stageRunName(name: String?) {
		startedRunName = name
	}

	/**
	 * Before [context] runs (Issue #1622): clear the operator display and install its act observers on the
	 * context, so every counted act of the run reaches the Warnings tab.
	 */
	fun prepareRun(context: SimulationContext) {
		runEndDisplay?.runStarting(context)
	}

	/**
	 * The shown context was replaced (Issue #1622): a manual stop's run end still handed off for the old context no
	 * longer reaches the operator display.
	 */
	fun contextReplaced() {
		runEndDisplay?.contextReplaced()
		// Issue #1990: "No dispatcher" belonged to the replaced context's run.
		dispatcherControlPanel.hasDispatcher = true
	}

	/**
	 * The RUNNING transition: capture this run's scope-bound collaborators, wire the dispatcher
	 * panel and start the KPI dashboard. [context] and [runner] are read by [Frame] as
	 * `currentSimulationContext` / `simulationController.runner` at the transition.
	 */
	fun onRunning(
		context: SimulationContext?,
		runner: SimulationRunner?
	) {
		// Capture now so the STOPPED transition logs metrics for the run that just
		// ended, not whatever context happens to be current when STOPPED fires.
		wiredMeasuringAdapter = context?.scope?.publishedOrNull<MeasuringPlanAdapter>()
		// SP2c.22 (#845): capture DispatcherRunRecorder at RUNNING so the STOPPED
		// transition can call finish() and logFinalSummary() for this specific run.
		wiredRunRecorder = context?.scope?.getOrNull<DispatcherRunRecorder>()
		// Issue #847 round 4 (R4-5): capture the scope alongside the recorder so
		// STOPPED can also persist the run snapshot. Until round 4 the GUI called
		// finish() but nothing ever wrote the result, and nothing fed onTick or
		// onActionOutcome — so what it froze and discarded was an all-zero snapshot.
		wiredRunScope = context?.scope
		// Issue #1328: the run JSON names the example or XML file this run started from.
		wiredRunName = startedRunName
		startedRunName = null
		// Wire DispatcherControlPanel with DispatcherModeState from the active context (Issue #561)
		wireDispatcherControlPanel(runner)
		// Issue #1624: the queue and last-cycle lines read the run's published values on a Swing timer.
		dockRefresher.start(context)
		// Issue #675: start the dashboard on this run's metrics service (read only through
		// its cross-thread-safe latestSnapshot / latestOpenContentions).
		context?.scope?.let { runScope ->
			runScope.getOrNull<MetricsCollectionService>()?.let {
				val trainWait = runScope.getOrNull<MetricsConfig>()?.isEnabled(MetricGroup.TRAIN_WAIT) ?: true
				dashboardPanel.start(it, trainWait)
			}
		}
	}

	/**
	 * Detaches this run's wiring from the panel: the decision sink, the SEMI_AUTO approver and the
	 * panel's mode state. Called by the STOPPED transition first (a failure here can never skip the
	 * safety-motivated detach calls) and by editing mode, which may switch without a prior STOPPED
	 * (e.g. a context swap while the simulation is not running).
	 */
	fun detachFromStaleRun() {
		// Detach the decision sink first so the sim thread can no longer push
		// applied decisions into the panel, then clear panel state (Issue #561).
		wiredDecisionHub?.setSink(null)
		wiredDecisionHub = null
		// Detach the SEMI_AUTO approver so the sim thread cannot call a stale
		// dialog after the GUI is torn down (Issue #806, SP2b.6 follow-up).
		// Issue #1619: the rows of the stopped run stay readable until the next run binds its own holder.
		dispatcherControlPanel.modeState = null
		dispatcherControlPanel.clearRationale()
		// Issue #1624: the dock line keeps the run's last values; nothing refreshes it until the next run.
		dockRefresher.stop()
	}

	/**
	 * One last dashboard poll, then stop (Issue #675). It reads the run record after any stop and
	 * retries a missing one briefly (Issue #1326): since Issue #1586 STOPPED comes after the simulation thread
	 * ended, so only a run whose RunEnded never came (an abandoned run) misses it. [manual] makes the end cause read
	 * MANUAL_STOP, as the run JSON does (Issue #1990); it is `false` for an abandoned run, whose run JSON reads
	 * ENGINE_STALLED also after a user stop.
	 */
	fun stopDashboard(manual: Boolean) {
		dashboardPanel.stop(manual = manual)
	}

	/**
	 * Finishes the run record of the run that just ended ([runEndCause] captured before the EDT
	 * hand-off), releases the cached Koog agent, and returns the persisted end cause so the caller
	 * can update the STARVED indicator; `null` when no scope was captured (a context set outside the
	 * RUNNING transition): the fallback finishes the recorder alone so the run is still finished and
	 * summarised.
	 *
	 * Placed after the safety-motivated detach calls so a failure here can never skip them.
	 *
	 * @param processFailure The process failure that ended the run (Issue #1112), persisted with it; `null`
	 *   when none did.
	 * @param stalledAt The last simulated time of a run the engine-liveness watchdog abandoned (Issue #1485), or
	 *   `null`. Its run thread still spins, so the recorder is not finished: the same minimal run JSON the `example`
	 *   sink writes ([DispatcherRunSummaries.persistEngineStall]) records the stall time instead.
	 * @param dispatcherJoinTimeoutSeconds The join bound when the join of the dispatcher thread at the run's end timed
	 *   out (Issue #1586), recorded in the run JSON; `null` when the join completed or the run had no dispatcher thread.
	 * @param failure The error that ended the run (Issue #1957), shown as one sentence; `null` when none did.
	 * @param runEndTime The simulated time the run reached, stamped on the run-end notices (Issue #1622); `null` when
	 *   unknown (0 is shown). A stall stamps [stalledAt] instead.
	 */
	fun finishRun(
		runEndCause: RunEndCause,
		processFailure: ProcessFailure? = null,
		stalledAt: Double? = null,
		dispatcherJoinTimeoutSeconds: Double? = null,
		runEndTime: Double? = null,
		failure: SimulationException? = null
	): RunEndCause? {
		// Log the dispatcher's final PlannerMetricsSnapshot for the run that just
		// ended (captured at RUNNING time). Null for every example except
		// shuntingLoopAI (see ExampleRegistry.createShuntingLoopAIGuiExample).
		wiredMeasuringAdapter?.logFinalSummary()
		wiredMeasuringAdapter = null
		// SP2c.22 (#845): finish the run recorder and log its final summary.
		// Round 4 (R4-5): finishAndPersist performs finish() + logFinalSummary() and
		// then writes the snapshot under build/reports/dispatcher-runs/<arm>/, giving
		// SP2c.23's aggregator (#846) a producer. Until round 4 the GUI called finish()
		// but nothing wrote the result, and nothing fed onTick/onActionOutcome, so the
		// frozen snapshot was all zeroes and was then discarded. It is a no-op for a
		// context that wired no dispatcher, and idempotent per run.
		// Issue #930: finishAndPersist decides the cause actually recorded — a natural
		// completion over a railway that achieved nothing becomes STARVED — and hands
		// it back so the verdict reaches the user instead of only the log file.
		val runScope = wiredRunScope
		// A stall prefers its own time: the final paced time is a non-null 0.0 when no paced gap was published.
		val endTime = stalledAt ?: runEndTime ?: 0.0
		val persistedEndCause: RunEndCause? =
			if (runScope != null && stalledAt != null) {
				DispatcherRunSummaries.persistEngineStall(runScope, stalledAt, wiredRunName, dispatcherJoinTimeoutSeconds)
				showSafely {
					runEndDisplay?.runEnded(RunEndCause.ENGINE_STALLED, null, endTime, final = true, failure = failure)
				}
				RunEndCause.ENGINE_STALLED
			} else if (runScope != null) {
				val persisted =
					DispatcherRunSummaries.finishAndPersist(
						runScope,
						runEndCause,
						wiredRunName,
						processFailure,
						dispatcherJoinTimeoutSeconds
					)
				showSafely { showRunEnd(persisted, endTime, failure) }
				persisted.endCause
			} else {
				// No scope captured: fall back to the recorder alone so the run is still
				// finished and summarised.
				wiredRunRecorder?.finish(runEndCause)
				// The arm default (true) is safe here: a wired recorder implies a wired scope, because onRunning captures
				// both from one context and finishRun clears them together, so this fallback cannot run for a dispatcher-less
				// run. If that capture pattern changes, revisit (Issue #1955).
				wiredRunRecorder?.logFinalSummary()
				showSafely { runEndDisplay?.runEnded(runEndCause, null, endTime, final = true, failure = failure) }
				null
			}
		// #1096 review: release the cached Koog agent AFTER persistence, through
		// DispatcherRunLifecycle (falls back to a bare KoogAgentPlanAdapter,
		// swallows exceptions) and off the EDT — a throwing release can no
		// longer lose the run JSON or the STARVED verdict (#930), and the EDT
		// never blocks on the agent's runBlocking close bridge (Issue #1072).
		DispatcherRunLifecycle.releaseKoogAgentInBackground(runScope)
		wiredRunRecorder = null
		wiredRunScope = null
		wiredRunName = null
		return persistedEndCause
	}

	/**
	 * Hands the run end [persisted] recorded to the operator display (Issue #1622): its end cause and snapshot now; a
	 * manual stop's handed-off run end delivers its snapshot again on the EDT when it completes, and only then lists
	 * the run-end notices. A failed hand-off shows nothing more (its failure is logged where it happened). The
	 * deferred delivery carries the display generation of this run end, so it is dropped once the next run started or
	 * the context was replaced. Its R9 entries are built on the completing thread, before the hand-off to the EDT.
	 */
	private fun showRunEnd(
		persisted: DispatcherRunSummaries.Persisted,
		endTime: Double,
		failure: SimulationException?
	) {
		val display = runEndDisplay ?: return
		val pending = persisted.pendingSnapshot
		val generation = display.generation
		display.runEnded(
			persisted.endCause,
			persisted.snapshot,
			endTime,
			final = pending == null,
			generation,
			failure = failure
		)
		pending?.thenAccept { snapshot ->
			// On the run-end persistence thread: the R9 entries convert the whole command stream, so not on the EDT.
			val breaches = RunNoticeLog.breachNotices(snapshot, endTime)
			SwingUtilities.invokeLater {
				showSafely {
					display.runEnded(persisted.endCause, snapshot, endTime, final = true, generation, breaches, failure)
				}
			}
		}
	}

	/**
	 * Runs one hand-off to the operator display (Issue #1622) so that its failure is logged, never thrown: it sits
	 * between the run's persistence and the Koog agent's release (#1096), which it must never skip. Only the EDT runs
	 * it, so no kDisco process control can pass through.
	 */
	private fun showSafely(show: () -> Unit) {
		try {
			show()
		} catch (e: Exception) {
			logger.warn(e) { "The operator display of the run end failed; the run end goes on without it" }
		}
	}

	/**
	 * Wires the [DispatcherControlPanel] with the active context's [DispatcherModeState] (Issue
	 * #561), the decision-listener hub (SP2b.6) and the SEMI_AUTO approver (Issue #806).
	 */
	private fun wireDispatcherControlPanel(runner: SimulationRunner?) {
		// Cast to DefaultSimulationContext is necessary to access the Koin scope.
		// SimulationContext interface does not expose the scope (by design);
		// only DefaultSimulationContext provides Koin DI bindings like DispatcherModeState.
		// This is acceptable because the dispatcher-agent module is only used with
		// DefaultSimulationContext implementations created by DefaultSimulationContextFactory.
		val simContext = runner?.simulationContext
		val context = simContext as? DefaultSimulationContext
		// Owner ruling R52 (Issue #1587): the model line, from the start of the run.
		DispatcherModelLine.bind(dispatcherControlPanel, context)
		if (context == null) {
			logger.debug {
				"Context type ${simContext?.let { it::class.simpleName }} is not DefaultSimulationContext; " +
					"dispatcher control panel remains disabled (backward compatible)"
			}
			return
		}
		try {
			val modeState = context.scope.getOrNull<DispatcherModeState>()
			if (modeState != null) {
				dispatcherControlPanel.hasDispatcher = DispatcherRunSummaries.wiresDispatcher(context.scope)
				dispatcherControlPanel.modeState = modeState
				// The operator's combo-box selection propagates to the shared DispatcherModeState override.
				// In SEMI_AUTO mode each decision waits as a non-modal row in the dock (Issue #1619, wired below).
				dispatcherControlPanel.onModeChanged = { mode -> modeState.setOverride(mode) }
				// The "Why this route?" button shows the last decision's rationale in a modal dialog.
				dispatcherControlPanel.onRationale = { rationale ->
					JOptionPane.showMessageDialog(
						dialogOwner,
						formatRationale(rationale),
						"Dispatcher decision rationale",
						JOptionPane.INFORMATION_MESSAGE
					)
				}
				// The sim-thread applier pushes every applied decision through the hub;
				// marshal the update onto the EDT before touching the panel.
				val hub = context.scope.getOrNull<DispatchDecisionListenerHub>()
				if (hub != null) {
					hub.setSink { _ ->
						SwingUtilities.invokeLater {
							dispatcherControlPanel.updateDecisionRationale()
						}
					}
					wiredDecisionHub = hub
				} else {
					logger.debug { "DispatchDecisionListenerHub not available in context scope; rationale button will have no feed" }
				}
				// Issue #1619: the SEMI_AUTO rows, non-modal; a stale row adds one Warnings entry.
				dispatcherControlPanel.semiAutoRows.onStaleRow = { view ->
					runEndDisplay?.staleRow(view, runner.pacedSimulationTime())
				}
				dispatcherControlPanel.semiAutoRows.bind(context.scope.getOrNull<SemiAutoRowHolder>())
			} else {
				logger.debug { "DispatcherModeState not available in context scope; dispatcher control panel remains disabled" }
			}
		} catch (e: Exception) {
			logger.debug(e) {
				"Failed to wire DispatcherModeState to control panel; dispatcher control panel remains disabled " +
					"(backward compatible)"
			}
		}
	}

	/**
	 * Registers the conflict-detected listener to drive [ConflictResolutionPanel] (Goal 9 SP5).
	 * The listener is delivered on the simulation thread; UI updates are dispatched to the EDT.
	 * The resolver comes from the context's Koin scope. The suggestions are advisory: nothing
	 * records the operator's choice, and the panel's Apply stays disabled until Goal 9C (Issue #1443)
	 * (the in-run preference learning of Goal 9 SC3 + SC4 was removed by Issue #1454).
	 */
	fun wireConflictResolution(context: SimulationContext) {
		val resolver = context.scope.get<ConflictResolver>()

		context.onConflictDetectedEvent { conflict ->
			val resolutions = resolver.generateResolutions(conflict)
			conflictResolutionPanel.showResolutions(conflict, resolutions)
			logger.debug {
				"ConflictDetectedEvent: ${conflict.trainId} vs ${conflict.conflictingTrainId} " +
					"on block ${conflict.block.name} — ${resolutions.size} resolution candidates shown"
			}
		}
	}
}
