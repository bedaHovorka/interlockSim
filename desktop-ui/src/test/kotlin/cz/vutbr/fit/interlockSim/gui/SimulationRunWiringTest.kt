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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.DispatcherRunLifecycle
import cz.vutbr.fit.interlockSim.DispatcherRunSummaries
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.gui.conflict.ConflictResolutionPanel
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.DispatchDecisionListenerHub
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.StandstillDetails
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictDetectedEvent
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictResolution
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictResolver
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsCollectionService
import cz.vutbr.fit.interlockSim.sim.metrics.MetricsConfig
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createMockShuntingContext
import cz.vutbr.fit.interlockSim.testutil.flushEDT
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.core.scope.Scope
import org.koin.mp.KoinPlatformTools
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import cz.vutbr.fit.interlockSim.context.SimulationContext as SimContext

/**
 * The headless unit tests of [SimulationRunWiring] (PR #1430 coverage) on a real mock context:
 * the RUNNING captures (scope, recorder, adapter, run name), the dispatcher panel wiring, the
 * KPI dashboard's lifecycle, the STOPPED detach and finish with the load-bearing order
 * (detach first, Koog release after persistence), and the run-name transport to
 * [DispatcherRunSummaries.finishAndPersist] (Issue #1328).
 *
 * The hub and gateway collaborator wiring behind the panel is covered by their own suites in
 * `:core` (the hub's and the gateway's tests); here the wiring is asserted through the
 * observable panel state and the real hub's no-crash behavior. The recorder-fallback branch (a
 * run finished whose transition never captured a scope) is not reachable from an outside
 * caller: `onRunning` captures the scope and the recorder together, so that path stays covered
 * by the frame-level suites' late-STOPPED scenarios.
 */
@DisplayName("SimulationRunWiring (headless)")
class SimulationRunWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val context: SimContext by lazy { createMockShuntingContext() }

	/**
	 * A castable default context whose scope is THE scope the wiring captures (`context.scope`),
	 * so every declare/publish lands where `onRunning` reads and the panel's cast succeeds.
	 */
	private val castableContext: DefaultSimulationContext by lazy {
		mockk(relaxed = true) { every { scope } returns context.scope }
	}

	private val dispatcherControlPanel = DispatcherControlPanel()
	private val dashboardPanel = MetricsDashboardPanel()
	private val conflictResolutionPanel = ConflictResolutionPanel()
	private val wiring = SimulationRunWiring(dispatcherControlPanel, dashboardPanel, conflictResolutionPanel, null)

	private val runner: SimulationRunner by lazy {
		mockk(relaxed = true) {
			every { simulationContext } returns castableContext
		}
	}
	private val recorder: DispatcherRunRecorder by lazy { mockk(relaxed = true) }
	private val measuringAdapter: MeasuringPlanAdapter by lazy { mockk(relaxed = true) }
	private val metrics: MetricsCollectionService by lazy { mockk(relaxed = true) }
	private val metricsConfig: MetricsConfig by lazy {
		mockk(relaxed = true) { every { isEnabled(any()) } returns true }
	}

	/** A scope with no dispatcher bindings, for the backward-compatible wiring path. */
	private val emptyScope: Scope by lazy {
		KoinPlatformTools.defaultContext().get().createScope<Any>("wiring-test-empty-scope")
	}

	private val emptyContext: SimContext by lazy {
		mockk(relaxed = true) { every { scope } returns emptyScope }
	}

	private val emptyRunner: SimulationRunner by lazy {
		val emptyCastable: DefaultSimulationContext by lazy {
			mockk(relaxed = true) { every { scope } returns emptyScope }
		}
		mockk(relaxed = true) { every { simulationContext } returns emptyCastable }
	}

	/**
	 * Builds the mocks before a test starts its `@Timeout` clock, and off the EDT (Issue #1790).
	 * The assertion only forces the lazy values.
	 *
	 * MockK changes each real class the first time a test JVM mocks it. In the unfiltered
	 * `:desktop-ui:test` plan on a 24-core machine, the first test of this class took about 22 s,
	 * and a thread dump showed that work on the EDT, inside its first `invokeAndWait`. Alone, the
	 * test took 2.7 s. Why it is that much slower in the full plan is not established: the issue
	 * also reports the timeout with one test fork, which was not reproduced.
	 */
	@BeforeEach
	fun buildMocks() {
		assertThat(listOf<Any>(context, runner, recorder, measuringAdapter, metrics, metricsConfig)).hasSize(6)
	}

	@AfterEach
	fun tearDown() {
		SwingUtilities.invokeAndWait {
			dashboardPanel.stop(manual = false)
		}
	}

	@Test
	@DisplayName("onRunning wires the panel with the scope's resolved mode state")
	fun onRunningWiresThePanel() {
		SwingUtilities.invokeAndWait { wiring.onRunning(context, runner) }

		val resolvedModeState: DispatcherModeState? =
			context.scope.getOrNull<DispatcherModeState>()
		assertThat(resolvedModeState).isNotNull()
		SwingUtilities.invokeAndWait {
			assertThat(dispatcherControlPanel.modeState).isEqualTo(resolvedModeState)
		}
	}

	@Test
	@DisplayName("a scope without the dispatcher bindings keeps the panel disabled (backward compatible)")
	fun onRunningStaysBackwardCompatible() {
		SwingUtilities.invokeAndWait { wiring.onRunning(emptyContext, emptyRunner) }

		SwingUtilities.invokeAndWait {
			assertThat(dispatcherControlPanel.modeState).isNull()
		}
	}

	@Test
	@DisplayName("onRunning starts the KPI dashboard on the run's metrics service")
	fun onRunningStartsTheDashboard() {
		SwingUtilities.invokeAndWait {
			context.scope.declare(metrics)
			context.scope.declare(metricsConfig)
		}
		SwingUtilities.invokeAndWait { wiring.onRunning(context, runner) }

		// start polls synchronously once (MetricsDashboardPanel.start's first poll)
		SwingUtilities.invokeAndWait {
			verify(exactly = 1) { metrics.latestSnapshot() }
		}
	}

	@Test
	@DisplayName("detachFromStaleRun clears the dispatcher panel state")
	fun detachClearsThePanelState() {
		SwingUtilities.invokeAndWait { wiring.onRunning(context, runner) }
		assertThat(dispatcherControlPanel.modeState).isNotNull()

		val hub = context.scope.getOrNull<DispatchDecisionListenerHub>()!!
		SwingUtilities.invokeAndWait {
			hub.onDecisionApplied(mockk(relaxed = true))
			wiring.detachFromStaleRun()
			hub.onDecisionApplied(mockk(relaxed = true))
		}

		SwingUtilities.invokeAndWait {
			assertThat(dispatcherControlPanel.modeState).isNull()
		}
	}

	@Test
	@DisplayName("finishRun persists through the recorder and releases the agent after the finish")
	fun finishRunPersistsThenReleases() {
		SwingUtilities.invokeAndWait {
			context.scope.declare(recorder)
			context.scope.publish<MeasuringPlanAdapter>(measuringAdapter)
		}
		SwingUtilities.invokeAndWait { wiring.onRunning(context, runner) }

		SwingUtilities.invokeAndWait { wiring.finishRun(RunEndCause.MANUAL_STOP) }

		// The Koog release runs on a background thread after persistence: poll it first.
		verify(timeout = HANG_GUARD_MILLIS, exactly = 1) { measuringAdapter.releaseAgent() }
		SwingUtilities.invokeAndWait {
			verify(exactly = 1) { measuringAdapter.logFinalSummary() }
			// #1096 review: the persistence happens BEFORE the release.
			verifyOrder {
				recorder.recordRailwayOutcome(any())
				recorder.finish(any())
				recorder.logFinalSummary(wiredDispatcher = false)
				measuringAdapter.releaseAgent()
			}
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("the run name staged before RUNNING reaches finishAndPersist as the example name")
	fun stagedRunNameReachesThePersister() {
		SwingUtilities.invokeAndWait {
			context.scope.declare(recorder)
			wiring.stageRunName("staged-example")
			wiring.onRunning(context, runner)
		}

		mockkObject(DispatcherRunSummaries)
		try {
			every { DispatcherRunSummaries.finishAndPersist(any(), any(), eq("staged-example")) } answers { callOriginal() }
			SwingUtilities.invokeAndWait { wiring.finishRun(RunEndCause.MANUAL_STOP) }
			verify(exactly = 1) { DispatcherRunSummaries.finishAndPersist(any(), any(), "staged-example") }
		} finally {
			unmockkObject(DispatcherRunSummaries)
		}
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("finishRun hands the process failure and its end cause to finishAndPersist (Issue #1112)")
	fun finishRunPassesTheProcessFailure() {
		SwingUtilities.invokeAndWait {
			context.scope.declare(recorder)
			wiring.onRunning(context, runner)
		}
		val failure = ProcessFailure("T1", "SimulationException", "Fault injected by the test", 12.0)

		mockkObject(DispatcherRunSummaries)
		try {
			every { DispatcherRunSummaries.finishAndPersist(any(), any(), any(), any()) } answers { callOriginal() }
			SwingUtilities.invokeAndWait { wiring.finishRun(RunEndCause.PROCESS_FAILED, failure) }
			verify(exactly = 1) {
				DispatcherRunSummaries.finishAndPersist(any(), RunEndCause.PROCESS_FAILED, any(), failure)
			}
		} finally {
			unmockkObject(DispatcherRunSummaries)
		}
	}

	// ── Issue #1622: the run end reaches the operator display ──

	private val runEndNotices = mutableListOf<CollisionWarning.RunNotice>()

	private val runEndDisplay: RunEndDisplay by lazy { RunEndDisplay(dashboardPanel, { runEndNotices += it }) }

	private val displayedWiring: SimulationRunWiring by lazy {
		SimulationRunWiring(dispatcherControlPanel, dashboardPanel, conflictResolutionPanel, null, runEndDisplay)
	}

	private fun dashboardText(name: String): String {
		var text = ""
		SwingUtilities.invokeAndWait { text = dashboardPanel.textOf(name) }
		return text
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("finishRun shows the persisted end cause and snapshot on the dashboard (Issue #1622)")
	fun finishRunShowsTheRunEnd() {
		SwingUtilities.invokeAndWait { displayedWiring.onRunning(context, runner) }
		val snapshot =
			RunHealthTextTest.llmSnapshot(RunEndCause.DISPATCHER_IDLE, mapOf(CountedAutomatic.SWEEP_STALE to 1L))

		mockkObject(DispatcherRunSummaries)
		try {
			every { DispatcherRunSummaries.finishAndPersist(any(), any(), any(), any(), any()) } returns
				DispatcherRunSummaries.Persisted(null, RunEndCause.DISPATCHER_IDLE, RailwayOutcome.UNMEASURED, snapshot = snapshot)
			SwingUtilities.invokeAndWait { displayedWiring.finishRun(RunEndCause.DISPATCHER_IDLE) }
		} finally {
			unmockkObject(DispatcherRunSummaries)
		}

		assertThat(dashboardText(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("Failed: dispatcher idle")
		assertThat(dashboardText(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run not clean: 0 expiries, 1 sweeps")
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a manual stop's deferred snapshot updates the dashboard when it arrives (Issue #1622)")
	fun deferredSnapshotUpdatesTheDashboard() {
		SwingUtilities.invokeAndWait { displayedWiring.onRunning(context, runner) }
		val pending = CompletableFuture<DispatcherRunSnapshot?>()

		mockkObject(DispatcherRunSummaries)
		try {
			every { DispatcherRunSummaries.finishAndPersist(any(), any(), any(), any(), any()) } returns
				DispatcherRunSummaries.Persisted(
					null,
					RunEndCause.MANUAL_STOP,
					RailwayOutcome.UNMEASURED,
					CompletableFuture(),
					pendingSnapshot = pending
				)
			SwingUtilities.invokeAndWait { displayedWiring.finishRun(RunEndCause.MANUAL_STOP) }
		} finally {
			unmockkObject(DispatcherRunSummaries)
		}
		assertThat(dashboardText(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run: –")

		pending.complete(RunHealthTextTest.llmSnapshot(RunEndCause.MANUAL_STOP))
		flushEDT()

		assertThat(dashboardText(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run not clean: 0 expiries, 0 sweeps")
		assertThat(dashboardText(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("")
	}

	/** Runs and manual-stops a run whose run end is handed off: the snapshot arrives when the returned future completes. */
	private fun finishWithPendingSnapshot(): CompletableFuture<DispatcherRunSnapshot?> {
		SwingUtilities.invokeAndWait { displayedWiring.onRunning(context, runner) }
		val pending = CompletableFuture<DispatcherRunSnapshot?>()
		mockkObject(DispatcherRunSummaries)
		try {
			every { DispatcherRunSummaries.finishAndPersist(any(), any(), any(), any(), any()) } returns
				DispatcherRunSummaries.Persisted(
					null,
					RunEndCause.MANUAL_STOP,
					RailwayOutcome.UNMEASURED,
					CompletableFuture(),
					pendingSnapshot = pending
				)
			SwingUtilities.invokeAndWait { displayedWiring.finishRun(RunEndCause.MANUAL_STOP) }
		} finally {
			unmockkObject(DispatcherRunSummaries)
		}
		return pending
	}

	/** A late snapshot of the stopped run, with a row past the bound, so a delivered one would list a summary. */
	private val lateSnapshot: DispatcherRunSnapshot
		get() = RunHealthTextTest.llmSnapshot(RunEndCause.MANUAL_STOP, mapOf(CountedAutomatic.SWEEP_PHANTOM to 21L))

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a manual stop's late R9 entries are built off the EDT, which only lists them (Issue #1622)")
	fun lateBreachNoticesAreBuiltOffTheEdt() {
		val pending = finishWithPendingSnapshot()
		val onEdt = mutableListOf<Boolean>()

		mockkObject(RunNoticeLog.Companion)
		try {
			every { RunNoticeLog.breachNotices(any(), any()) } answers {
				synchronized(onEdt) { onEdt += SwingUtilities.isEventDispatchThread() }
				callOriginal()
			}
			// Completed by the run-end persistence thread in production; any thread but the EDT here.
			pending.complete(lateSnapshot)
			flushEDT()
		} finally {
			unmockkObject(RunNoticeLog.Companion)
		}

		assertThat(onEdt.toList()).containsExactly(false)
		assertThat(runEndNotices.map { it.text }).containsExactly("Sweep (phantom): 21 acts, 0 listed")
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a stopped run's late snapshot does not reach the next run's display (Issue #1622)")
	fun lateSnapshotDoesNotReachTheNextRun() {
		val pending = finishWithPendingSnapshot()
		SwingUtilities.invokeAndWait { displayedWiring.prepareRun(context) }
		runEndNotices.clear()

		pending.complete(lateSnapshot)
		flushEDT()

		assertThat(dashboardText(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run: –")
		assertThat(runEndNotices).isEmpty()
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a stopped run's late snapshot does not reach the display of a replaced context (Issue #1622)")
	fun lateSnapshotDoesNotReachAReplacedContext() {
		val pending = finishWithPendingSnapshot()
		SwingUtilities.invokeAndWait { displayedWiring.contextReplaced() }

		pending.complete(lateSnapshot)
		flushEDT()

		assertThat(dashboardText(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run: –")
		assertThat(runEndNotices).isEmpty()
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a stall with no paced gap stamps its notices with the stall time, not 0 (Issue #1622)")
	fun stallStampsTheStallTime() {
		SwingUtilities.invokeAndWait { displayedWiring.onRunning(context, runner) }
		repeat(21) { runEndDisplay.sweepObserver.onAct("T$it", CountedAutomatic.SWEEP_STALE, it.toDouble()) }
		flushEDT()
		runEndNotices.clear()

		// The controller's final paced time is a non-null 0.0 when no paced gap was published.
		SwingUtilities.invokeAndWait {
			displayedWiring.finishRun(RunEndCause.ENGINE_STALLED, stalledAt = 12.0, runEndTime = 0.0)
		}

		assertThat(runEndNotices.map { it.time }).containsExactly(12.0)
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a display that throws still releases the Koog agent and returns the end cause (Issue #1622)")
	fun throwingDisplayStillReleasesTheAgent() {
		SwingUtilities.invokeAndWait { displayedWiring.onRunning(context, runner) }
		// A key that is no number fails the p95 of the run-health lines.
		val broken =
			RunHealthTextTest
				.llmSnapshot(RunEndCause.DISPATCHER_IDLE)
				.copy(drainLagDnDistribution = mapOf("not a tick" to 1L))
		var returned: RunEndCause? = null

		mockkObject(DispatcherRunSummaries, DispatcherRunLifecycle)
		try {
			every { DispatcherRunSummaries.finishAndPersist(any(), any(), any(), any(), any()) } returns
				DispatcherRunSummaries.Persisted(null, RunEndCause.DISPATCHER_IDLE, RailwayOutcome.UNMEASURED, snapshot = broken)
			every { DispatcherRunLifecycle.releaseKoogAgentInBackground(any()) } just Runs
			SwingUtilities.invokeAndWait { returned = displayedWiring.finishRun(RunEndCause.DISPATCHER_IDLE) }

			verify(exactly = 1) { DispatcherRunLifecycle.releaseKoogAgentInBackground(context.scope) }
		} finally {
			unmockkObject(DispatcherRunSummaries, DispatcherRunLifecycle)
		}
		assertThat(returned).isEqualTo(RunEndCause.DISPATCHER_IDLE)
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("an engine stall shows its watchdog line without a snapshot (Issue #1622)")
	fun engineStallShowsItsLine() {
		SwingUtilities.invokeAndWait { displayedWiring.onRunning(context, runner) }

		SwingUtilities.invokeAndWait { displayedWiring.finishRun(RunEndCause.ENGINE_STALLED, stalledAt = 12.0) }

		assertThat(dashboardText(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("Failed: engine stalled (watchdog)")
		assertThat(dashboardText(MetricsDashboardPanel.RUN_NAME)).isEqualTo("Run: –")
	}

	@Test
	@DisplayName("wireConflictResolution needs only the resolver: a conflict fills the panel, Apply stays disabled")
	fun wireConflictResolutionNeedsOnlyTheResolver() {
		// The scope holds the resolver and nothing else: no preference store (Issue #1454).
		val resolutions =
			listOf(
				ConflictResolution.HoldTrain(
					trainId = "Train-A",
					holdDurationSeconds = 30.0,
					affectedTrains = listOf("Train-A"),
					estimatedImpact = ConflictResolution.EstimatedImpact(30.0, "Hold Train-A for 30s")
				)
			)
		val resolver = mockk<ConflictResolver> { every { generateResolutions(any()) } returns resolutions }
		emptyScope.declare(resolver)
		val listener = slot<(ConflictDetectedEvent) -> Unit>()
		val conflictContext: SimContext =
			mockk(relaxed = true) {
				every { scope } returns emptyScope
				every { onConflictDetectedEvent(capture(listener)) } just Runs
			}

		SwingUtilities.invokeAndWait { wiring.wireConflictResolution(conflictContext) }
		val block = mockk<DynamicTrackBlock>(relaxed = true) { every { name } returns "Block-7" }
		val conflict = ConflictDetectedEvent(block, "Train-A", "Train-B", 12.5)
		listener.captured.invoke(conflict)
		flushEDT()

		verify(exactly = 1) { resolver.generateResolutions(conflict) }
		SwingUtilities.invokeAndWait {
			assertThat(conflictResolutionPanel.isVisible).isTrue()
			assertThat(conflictResolutionPanel.listModel.getElementAt(0)).isEqualTo(resolutions.single())
			assertThat(conflictResolutionPanel.applyButton.isEnabled).isFalse()
		}
	}

	@Test
	fun `a failed run shows its sentence in the window and a natural end none`() {
		val shown =
			SimulationRunWiring(
				dispatcherControlPanel,
				dashboardPanel,
				conflictResolutionPanel,
				null,
				RunEndDisplay(dashboardPanel, showNotice = {})
			)
		val failure =
			SimulationException(
				"stop",
				SimulationException("stop", StandstillDetails("Train #1", "S1", 180, atEntry = false)),
				null
			)

		shown.finishRun(RunEndCause.TERMINATED_EARLY, runEndTime = 198.4, failure = failure)

		assertThat(dashboardPanel.textOf(MetricsDashboardPanel.FAILURE_NAME))
			.contains("Train #1 waited 180 s at signal S1 and no route was set.")
		assertThat(dashboardPanel.tooltipOf(MetricsDashboardPanel.FAILURE_NAME))
			.isEqualTo("Run failed at 00:03:18.400: Train #1 waited 180 s at signal S1 and no route was set.")

		shown.finishRun(RunEndCause.NATURAL_COMPLETION, runEndTime = 198.4)

		assertThat(dashboardPanel.textOf(MetricsDashboardPanel.FAILURE_NAME)).isEqualTo("")
	}
}
