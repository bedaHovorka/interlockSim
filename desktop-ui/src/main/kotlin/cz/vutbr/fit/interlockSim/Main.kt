/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.Context
import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.EmptyContextException
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext.ReportType
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.isProcessControl
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.PREFLIGHT_FAILED_EXIT_CODE
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.di.guiModule
import cz.vutbr.fit.interlockSim.di.interlockSimModule
import cz.vutbr.fit.interlockSim.di.windowLayoutModule
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.LlmRunPreflight
import cz.vutbr.fit.interlockSim.dispatcher.PreflightVerdict
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher
import cz.vutbr.fit.interlockSim.dispatcher.sweep.AiSweepDriver
import cz.vutbr.fit.interlockSim.dispatcher.sweep.OllamaSweepPreflight
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGrid
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGridException
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepPreflightFailedException
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.gui.Frame
import cz.vutbr.fit.interlockSim.gui.RunRecipe
import cz.vutbr.fit.interlockSim.sim.TextReporter
import cz.vutbr.fit.interlockSim.sim.Verbosity
import cz.vutbr.fit.interlockSim.sim.metrics.performanceLine
import cz.vutbr.fit.interlockSim.sim.metrics.wireConflictOverlapCount
import io.github.oshai.kotlinlogging.KotlinLogging
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatform.getKoin
import org.slf4j.LoggerFactory
import java.awt.AWTError
import java.io.File
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private val logger = KotlinLogging.logger {}

/**
 * Main class, for run program
 *
 * usage: java cz.vutbr.fit.interlockSim.Main (sim|edit) [file]
 *        java cz.vutbr.fit.interlockSim.Main example name
 *
 * or: ant start
 *
 */
class Main {
	private val editingContextFactory: JvmEditingContextFactory by getKoin().inject()
	private val exampleRegistry: ExampleRegistry by getKoin().inject()
	private val simulationContextFactory: SimulationContextFactory by getKoin().inject()
	private val frame: Frame by lazy { getKoin().get<Frame>() }

	/** Shows a failed GUI start to the user: title and text. Replaced in tests. */
	internal var showGuiStartFailure: (String, String) -> Unit = ::showGuiStartFailureDialog

	/**
	 * Tells the user why a GUI mode did not start (Issue #1963): one line on the console, the stack trace of [cause] at
	 * debug level, a dialog, and then [exitAction] with [GUI_START_FAILED_EXIT_CODE].
	 */
	private fun reportGuiStartFailure(
		failure: GuiStartFailure,
		cause: Throwable?,
		exitAction: ((Int) -> Unit)?
	) {
		logger.error { failure.text }
		cause?.let { logger.debug(it) { "GUI start failed" } }
		try {
			showGuiStartFailure(failure.title, failure.text)
		} finally {
			exitAction?.invoke(GUI_START_FAILED_EXIT_CODE)
		}
	}

	/**
	 * Runs [open] on the event thread, then [afterOpen]. A window that cannot open (no display, for example) is a failed
	 * start ([reportGuiStartFailure]). A failure of [afterOpen] is not: the window is there and stays.
	 */
	private fun openWindow(
		exitAction: ((Int) -> Unit)?,
		open: () -> Unit,
		afterOpen: () -> Unit = {}
	) {
		fun attempt(action: () -> Unit): Boolean {
			val failure =
				try {
					action()
					return true
				} catch (e: Exception) {
					e
				} catch (e: AWTError) {
					e // DISPLAY names a screen that does not answer
				}
			reportGuiStartFailure(windowFailure(failure), failure, exitAction)
			return false
		}
		attempt { SwingUtilities.invokeLater { if (attempt(open)) afterOpen() } }
	}

	/**
	 * Opens the editor (`edit` mode), with the file of [args] if there is one.
	 *
	 * @param exitAction Ends the process after a failed start (Issue #1963). `null` (the default, for in-process callers
	 *   such as tests) never ends it; only `main` passes [PROCESS_EXIT].
	 */
	fun loadGui(
		args: Array<String>,
		exitAction: ((Int) -> Unit)? = null
	) {
		try {
			val context = createContext(args)
			openWindow(exitAction, open = {
				frame.setContext(context)
				frame.setVisible(true)
			})
		} catch (e: Exception) {
			reportGuiStartFailure(layoutStartFailure(args, e), e, exitAction)
		}
	}

	fun createContext(args: Array<String>): Context<*, *> {
		if (args.size > 1) {
			val userDir = File(".").canonicalFile
			val file = File(args[1]).canonicalFile
			if (!file.startsWith(userDir)) {
				val errorMsg =
					"Refusing to open file outside user directory. " +
						"Requested: '${file.path}', allowed base: '${userDir.path}'"
				throw ContextCreationException(errorMsg)
			}
			return editingContextFactory.createContext(file)
		}
		return editingContextFactory.createEmptyContext()
	}

	/**
	 * Runs the simulation of an XML file headless (`sim` mode), through [runSimulationContext].
	 *
	 * @param exitAction Ends the process when the run watchdog's engine-liveness trigger ended the run (Issue #1485).
	 *   `null` (the default, for in-process callers such as tests) never ends the process; only `main` passes
	 *   [PROCESS_EXIT].
	 * @return [RunOutcome.ENGINE_STALLED] for a run the engine-liveness trigger ended, [RunOutcome.TERMINATED_EARLY]
	 *   for a run that recorded a failure, threw a [SimulationException] (Issue #1988), or returned without reaching
	 *   an end time, [RunOutcome.NOT_STARTED] for a failure before the run, logged here, else [RunOutcome.COMPLETED].
	 *   `main` exits with the code of every outcome but [RunOutcome.COMPLETED] (Issue #2015: also `NOT_STARTED`).
	 */
	fun loadSim(
		args: Array<String>,
		exitAction: ((Int) -> Unit)? = null
	): RunOutcome {
		// Issue #1988: a simulation failure after this point is a failed run, not a run that never started.
		var runStarted = false
		try {
			// Get context and ensure it's a SimulationContext
			val rawContext = createContext(args)
			return rawContext.use { raw ->
				val context: SimulationContext =
					when (raw) {
						is SimulationContext -> {
							raw
						}

						is EditingContext -> {
							simulationContextFactory.createContext(raw)
						}

						else -> {
							throw ContextCreationException(
								"Unexpected context type: ${raw::class.java.name}"
							)
						}
					}
				// Only use context.use if it's a different instance from raw
				// (to avoid double-close when rawContext is already a SimulationContext)
				val runName = SimRunPersistence.runName(args.getOrNull(1))
				runStarted = true
				if (context === raw) {
					runSimulationContext(context, exitAction, runName)
				} else {
					context.use { runSimulationContext(it, exitAction, runName) } // context closed
				}
			} // rawContext closed
		} catch (e: ContextCreationException) {
			logger.error(e) { MSG_CONTEXT_CREATION_FAILED }
		} catch (e: EmptyContextException) {
			logger.error(e) { "User hasn't specified valid file" }
		} catch (e: SimulationException) {
			// A run's failure was logged with its throwable inside the run (runSimulationContext): not twice.
			logger.error { "Simulation failed: ${e.message}" }
			logger.debug(e) { "Simulation failure" }
			if (runStarted) return RunOutcome.TERMINATED_EARLY
		}
		return RunOutcome.NOT_STARTED
	}

	/**
	 * The run of `sim` mode on [context]: every report type, and the run watchdog's engine-liveness trigger armed
	 * with the [DispatcherRunConfig] settings (Issue #1485, ruling R8). A run that trigger ended calls [exitAction]
	 * with [ENGINE_STALLED_EXIT_CODE], also when the cancelled run returned within the grace period, and is
	 * [RunOutcome.ENGINE_STALLED]. Another failure that the run recorded without a throw (an `errorStop`), and a run
	 * that did not reach an end time, are [RunOutcome.TERMINATED_EARLY] (Issue #1988); a thrown one propagates.
	 *
	 * Issue #1625 (owner ruling R39): the run's FATAL capture starts before the run, and the run JSON is written
	 * after it -- for a natural end and for a failed run, before a failure propagates ([SimRunPersistence], filed
	 * under [runName]); a run that spins past the grace period gets the stall sink's minimal run JSON instead.
	 */
	internal fun runSimulationContext(
		context: SimulationContext,
		exitAction: ((Int) -> Unit)?,
		runName: String? = null
	): RunOutcome {
		// Issue #1625 review: one run JSON per run -- the stall sink's minimal one before the guard's exit, or the
		// run's own after it returned.
		val writeClaim = SimRunPersistence.WriteClaim()
		// Issue #1616: the sim mode's run JSON holds a measured R40 count; a context its wiring counts already keeps it.
		wireConflictOverlapCount(context)
		armEngineWatchdog(context, DispatcherRunConfig.fromProperties(), exitAction) { report ->
			SimRunPersistence.persistEngineStall(context, runName, report.simTime, writeClaim)
		}
		context.addReportTypes(*ReportType.values())
		RunFatalCapture.startIn(context.scope)
		// Ruling D1 of #1625: the run and its run-JSON write run bound to the run's capture.
		val outcome =
			RunFatalCapture.boundTo(RunFatalCapture.of(context.scope)) {
				try {
					runWithDispatcher(context.scope.dispatcherRuntimeOrNull(), joinBoundOf(context)) { context.run() }
					// An errorStop ends the run by a graceful stop: the recorded end decides (Issues #1724, #1988).
					recordedEndOf(context)?.let(::outcomeOfEarlyEnd) ?: outcomeOfReturnedRun(context)
				} catch (e: EngineStalledException) {
					// With its throwable: the stall is a FATAL the capture counts (Issue #1625 review).
					logger.error(e) { "Simulation ended early: ${e.message} Exiting $ENGINE_STALLED_EXIT_CODE." }
					RunOutcome.ENGINE_STALLED
				} catch (e: SimulationException) {
					// Logged in the run, so the capture counts it -- the context logs a process's raw failure, which
					// carries no FATAL marker; loadSim's catch, after the run JSON, logs no throwable (Issue #1625).
					logger.error(e) { "Simulation failed: ${e.message}" }
					throw e
				} finally {
					SimRunPersistence.persist(context, runName, writeClaim)
				}
			}
		// After the run JSON: the exit action ends the process (Issue #1625).
		if (outcome == RunOutcome.ENGINE_STALLED) exitAction?.invoke(ENGINE_STALLED_EXIT_CODE)
		return outcome
	}

	/**
	 * Runs a console example and reports whether it actually finished.
	 *
	 * ## Why this returns an outcome (Issue #847 round 3, PR #891 defect C)
	 *
	 * Every failure below is caught and logged, and kDisco's `Simulation.run()` returns `true`
	 * whether it reached the end time or its event queue simply drained. Nothing else on this path
	 * distinguishes a healthy run from a deadlocked one:
	 * `ThrottlingSimulationController.requestPause()` is a no-op, so a CRITICAL `CollisionWarning`
	 * has no observable effect either. Round 2's third verification run ended at simTime 72.0 s of a
	 * requested 600 s and still exited 0 — and #847's unattended sweep would have counted it as a
	 * valid data point.
	 *
	 * [RunCompletionCheck] compares reached against requested simulated time, and `main` turns the
	 * result into a process exit code. Reached time is tracked with a listener of this module's own
	 * rather than read from [TextReporter], whose `lastSimTime` is private and lives in `core/`.
	 *
	 * @param exitAction Ends the process when a run the run watchdog cancelled does not return within the grace
	 *   period (Issue #1485); `null` (the default, for in-process callers such as tests) never ends the process. Only
	 *   `main` passes [PROCESS_EXIT].
	 * @return [RunOutcome.COMPLETED] if simulated time reached the requested end time;
	 *   [RunOutcome.TERMINATED_EARLY] if a run started and stopped short of it;
	 *   [RunOutcome.NOT_STARTED] if no simulation ran at all (bad arguments, unknown example, or an
	 *   exception). The last is kept distinct because it is not a deadlock and must not be counted
	 *   as one, and because only [RunOutcome.TERMINATED_EARLY] forces a non-zero process exit.
	 */
	fun runExample(
		args: Array<String>,
		exitAction: ((Int) -> Unit)? = null
	): RunOutcome {
		if (args.size == 1) {
			logger.warn { "Available examples: ${exampleRegistry.getAvailableExamples()}\nUsage: example <name> <endTime>" }
			return RunOutcome.NOT_STARTED
		}

		val name = args[1]
		val exampleFactory = exampleRegistry.examples[name]

		if (exampleFactory == null) {
			logger.error { "Unknown example: $name" }
			logger.warn { "Available examples: ${exampleRegistry.getAvailableExamples()}" }
			return RunOutcome.NOT_STARTED
		}

		// Same argument the example factories read for their end time. A missing or unparseable
		// value leaves the factory to reject it; there is then no run to classify.
		val requestedEndTime = args.getOrNull(2)?.toDoubleOrNull()

		return try {
			val simulationContextFactory = getKoin().get<SimulationContextFactory>()
			runExampleContext(exampleFactory(simulationContextFactory, args), requestedEndTime, name, exitAction)
		} catch (e: ContextCreationException) {
			logger.error(e) { "Example context creation failed" }
			RunOutcome.NOT_STARTED
		} catch (e: SimulationException) {
			logger.error(e) { "Example simulation failed" }
			RunOutcome.NOT_STARTED
		} catch (e: EmptyContextException) {
			logger.error(e) { "Example simulation could not be started - empty context" }
			RunOutcome.NOT_STARTED
		} catch (e: Exception) {
			logger.error(e) { "Example initialization failed" }
			RunOutcome.NOT_STARTED
		}
	}

	/**
	 * Runs the example [context] that [runExample] built and classifies the run (Issue #1361: extracted so a
	 * test can hand it a context whose main process fails). Exceptions propagate to [runExample].
	 *
	 * The run watchdog's engine-liveness trigger is armed (Issue #1485, ruling R5 and R8) with the
	 * [DispatcherRunConfig] settings. A run it cancels and that returns is reported as [RunOutcome.ENGINE_STALLED];
	 * one that does not return within the grace period gets the minimal run JSON
	 * ([DispatcherRunSummaries.persistEngineStall]) and then [exitAction] with [ENGINE_STALLED_EXIT_CODE].
	 *
	 * A failed LLM run preflight (Issue #1626) starts no run and never calls [exitAction]: it returns
	 * [RunOutcome.PREFLIGHT_FAILED], and `main` exits with that outcome's code itself.
	 *
	 * @param exitAction Ends the process after the minimal run JSON. `null` (in-process callers such as tests)
	 *   abandons a spinning simulation thread instead; only `main` passes [PROCESS_EXIT], through [runExample].
	 */
	internal fun runExampleContext(
		context: SimulationContext,
		requestedEndTime: Double?,
		name: String,
		exitAction: ((Int) -> Unit)? = null
	): RunOutcome {
		// Issue #1626: the LLM run preflight, on this (worker) thread before the run starts; a failure starts no run.
		(LlmRunPreflight.check(context.scope) as? PreflightVerdict.Failed)?.let { return refusePreflight(context, it) }
		val config = context.scope.getOrNull<DispatcherRunConfig>() ?: DispatcherRunConfig.fromProperties()
		// Issue #1625: the run's FATAL capture counts from here until its run JSON is written, what this thread and the
		// threads it creates log (ruling D1: bound below).
		RunFatalCapture.startIn(context.scope)
		val capture = RunFatalCapture.of(context.scope)
		armEngineWatchdog(context, config, exitAction, headlessEngineStallSink(context, name))
		val reporter = TextReporter(Verbosity.DEFAULT)
		context.addPropertyChangeListener(reporter)
		val simTimeTracker = SimulationTimeTracker()
		context.addPropertyChangeListener(simTimeTracker)
		// Issue #847 cleanup pass: an example may declare its own SimulationController in
		// scope (e.g. createShuntingLoopAIExample's ThrottlingSimulationController, needed
		// to pace the async LLM planner). Without retrieving it here, run() would silently
		// default to NoOpSimulationController and the declared controller would never reach
		// the kDisco kernel loop it was built to pace.
		val controller = context.scope.publishedOrNull<SimulationController>() ?: NoOpSimulationController
		// runAndReport always returns or throws, so `use` itself yields the outcome (PR #1419).
		val outcome =
			context.use {
				try {
					RunFatalCapture.boundTo(capture) {
						runAndReport(it, controller, reporter, simTimeTracker, requestedEndTime, name)
					}
				} finally {
					// Issue #1072: release the cached Koog agent before the context/scope closes so
					// agent workers do not outlive the run -- also when the run threw (Issue #1361). The
					// shared Ollama executor stays open here — headless one-shot main closes it after the run
					// returns (see loadExample).
					DispatcherRunLifecycle.releaseKoogAgent(it.scope)
				}
			} // context closed after simulation
		return outcome
	}

	/**
	 * A failed LLM run preflight (Issue #1626): logs [verdict]'s English message, closes [context] without running it
	 * (no run JSON: no run started) and returns [RunOutcome.PREFLIGHT_FAILED], which `main` turns into exit code 5.
	 * It takes no exit action: nothing is left running, so `main` exits itself with the outcome's code.
	 */
	private fun refusePreflight(
		context: SimulationContext,
		verdict: PreflightVerdict.Failed
	): RunOutcome {
		logger.error { "${verdict.message} Exiting ${RunOutcome.PREFLIGHT_FAILED.exitCode}; no run started." }
		context.use { DispatcherRunLifecycle.releaseKoogAgent(it.scope) }
		return RunOutcome.PREFLIGHT_FAILED
	}

	/**
	 * The body of [runExampleContext] inside the context's `use`: runs [context], prints the summary and the
	 * run record, classifies the run and persists its JSON. A run that a process failure ended
	 * ([ProcessFailedException], Issue #1112; the main process's death, Issue #1361, is its
	 * [cz.vutbr.fit.interlockSim.exceptions.MainProcessFailedException] case) or the kernel's integration retry
	 * bound ended ([EngineRetryBoundException]) is reported as [RunOutcome.TERMINATED_EARLY] and still
	 * persisted, with the end cause [RunEndCause.PROCESS_FAILED] or [RunEndCause.ENGINE_RETRY_BOUND]: the
	 * context delivered its run end, so the run record exists. So is a run the run watchdog's idle-work trigger
	 * ended ([WatchdogStopException], Issue #1485), with the end cause [RunEndCause.DISPATCHER_IDLE]; a run its
	 * engine-liveness trigger ended is [RunOutcome.ENGINE_STALLED] (exit code 3) with [RunEndCause.ENGINE_STALLED].
	 * The same outcome covers the
	 * run-end process control the listener-guard contract lets leave [SimulationContext.run] (Issue #1324):
	 * a cancellation that escaped the run-end delivery, bare or carrying the main-process failure as its
	 * suppressed throwable. Any other failure propagates.
	 */
	private fun runAndReport(
		context: SimulationContext,
		controller: SimulationController,
		reporter: TextReporter,
		simTimeTracker: SimulationTimeTracker,
		requestedEndTime: Double?,
		name: String
	): RunOutcome {
		val runtime = context.scope.dispatcherRuntimeOrNull()
		val thrownEnd =
			try {
				// Issue #1585: the dispatcher thread starts before the run and stops in a finally after it; Issue
				// #1586: that finally also joins it, bounded, before the run JSON is written and the scope closes.
				runWithDispatcher(runtime, joinBoundOf(context)) { context.run(controller) }
				null
			} catch (e: ProcessFailedException) {
				logger.error(e) {
					"Example simulation ended early: process ${e.processFailure.processName} failed. " +
						"Exiting ${RunOutcome.TERMINATED_EARLY.exitCode}."
				}
				RunFailureEnd.of(e)
			} catch (e: EngineRetryBoundException) {
				logger.error(e) {
					"Example simulation ended early: the kernel reached its integration retry bound. " +
						"Exiting ${RunOutcome.TERMINATED_EARLY.exitCode}."
				}
				RunFailureEnd.of(e)
			} catch (e: WatchdogStopException) {
				// With its throwable: a watchdog stop is a FATAL the capture counts (Issue #1625 review).
				logger.error(e) {
					"Example simulation ended early: ${e.message} " +
						"Exiting ${outcomeOfEarlyEnd(RunFailureEnd.of(e)).exitCode}."
				}
				RunFailureEnd.of(e)
			} catch (e: Exception) {
				// The run-end process control of the listener-guard contract (Issue #1324): the escapee of the
				// run-end delivery, either a bare cancellation of a listener or one that carries the
				// failure the run itself threw as its suppressed throwable -- `endRun` added it there, and the
				// promise of its KDoc is that a headless report can still read the failure.
				val runFailure = RunFailureEnd.failureOf(e)
				if (runFailure == null && !isProcessControl(e)) {
					// Any other failure keeps its classification: it propagates and `runExample` reports it (Issue #1361).
					throw e
				}
				logger.error(e) {
					val detail =
						if (runFailure == null) {
							"the run end delivered kDisco process control (Issue #1324)"
						} else {
							"the run failed behind the run-end process control (Issue #1324)"
						}
					"Example simulation ended early: $detail. " +
						"Exiting ${RunOutcome.TERMINATED_EARLY.exitCode}."
				}
				RunFailureEnd.of(runFailure)
			}
		// Issue #1586: the run's one end cause decides; the classification above only builds the failure it holds.
		// Issue #1724: a run that threw nothing can still have recorded a failure (an errorStop), also near the horizon.
		val earlyEnd = recordedEndOf(context) ?: thrownEnd
		reporter.printSummary()
		// Issue #676 / #1306 (Goal 6 SP5, SP8): the run record and its performance row, the same two
		// lines the native CLI prints after its summary.
		context.getMetricsServices().getRunRecordSource().runRecord()?.let { record ->
			println(record.summaryLine())
			println(record.performanceLine())
		}
		// A dispatcher that gave up (AgentDriverLoop.stoppedByFailures) leaves the kDisco
		// kernel ticking on to the horizon with nobody dispatching, so sim-time alone
		// would report COMPLETED and the aggregator would count a dead run as a passing
		// data point. Read inside `use` -- the scope is gone once the context closes.
		val dispatcherGaveUp = context.scope.agentDriverLoopOrNull()?.stoppedByFailures == true
		val reachedSimTime = resolveReachedSimTime(simTimeTracker.lastSimTime, context.lastRunEndTime)
		val outcome =
			if (earlyEnd != null) {
				outcomeOfEarlyEnd(earlyEnd)
			} else {
				classifyRun(reachedSimTime, requestedEndTime, dispatcherGaveUp)
			}
		// Issue #847 rounds 3 and 4: report what the dispatcher actually did — routes the
		// orphan sweeper reclaimed, the planner's final cycle counts, and the
		// control-tick-to-decision chain. Read inside `use`: the scope is gone once the
		// context closes. Examples that wire no dispatcher agent report nothing.
		//
		// Round 4 (R4-2): logFinalSummary() previously had exactly one caller, the GUI
		// Frame, so a headless run emitted only the modulo-10 periodic lines — two per run
		// at the observed cycle counts, and none at the end. #847's sweep is headless by
		// definition, so every per-run number it needs has to be produced here.
		DispatcherRunSummaries.log(context.scope)
		// Round 4 (R4-5): persist the run as JSON so SP2c.23's aggregator (#846) has a
		// producer. SP2c.22 (#845) deferred the headless finish() to "the sweep driver",
		// but that driver is #847 — the task blocked on this pipeline producing anything —
		// so build/reports/dispatcher-runs/ was never created by any run at all.
		//
		// TERMINATED_EARLY maps to RunEndCause.TERMINATED_EARLY: a run that stopped short
		// of its requested horizon is not a natural completion, and RunReportAggregator.runPassed
		// requires `completedNaturally` (and, for an LLM or scripted run, the clean-run rule,
		// CleanRunRule, which also refuses an end cause other than natural completion; #1619).
		//
		// Issue #930: finishAndPersist may downgrade a NATURAL_COMPLETION to STARVED when the
		// railway achieved nothing. The process exit code is deliberately left alone — it is
		// already decided above from reached-versus-requested sim time, and a starved run did
		// reach its horizon. The sweep reads the verdict from the run JSON, not from `$?`.
		//
		// Issue #1112: a run a process failure or the kernel's retry bound ended keeps exit code 1
		// (TERMINATED_EARLY), but its run JSON names the cause and the process failure. Issue #1485: so does a
		// run the run watchdog's idle-work trigger ended (DISPATCHER_IDLE).
		DispatcherRunSummaries.finishAndPersist(
			context.scope,
			earlyEnd?.cause ?: outcome.toRunEndCause(),
			name,
			earlyEnd?.processFailure,
			runtime?.joinTimeoutSeconds
		)
		return outcome
	}

	/**
	 * The context's one recorded end cause (`DefaultSimulationContext.runEnd`, Issue #1586) as a [RunFailureEnd]:
	 * [RunFailureEnd.of] its failure, or `null` when the context recorded no failure (the host classifies the run
	 * itself; Issue #1724: the recorded end also decides when nothing was thrown).
	 */
	private fun recordedEndOf(context: SimulationContext): RunFailureEnd? =
		(context as? DefaultSimulationContext)
			?.runEnd
			?.value
			?.failure
			?.let { RunFailureEnd.of(it) }

	/**
	 * The outcome of a `sim` run that returned with no recorded failure (Issue #1988): [RunOutcome.TERMINATED_EARLY]
	 * when its run record says that no main loop reached an end time, as in the run JSON: it was stopped, or no event
	 * was left. A safeguard: the default main process of `sim` mode (`Generator`) never runs out of events. A context
	 * with no run record is [RunOutcome.COMPLETED].
	 */
	private fun outcomeOfReturnedRun(context: SimulationContext): RunOutcome {
		val record = context.getMetricsServices().getRunRecordSource().runRecord()
		if (record?.endTimeReached != false) {
			return RunOutcome.COMPLETED
		}
		logger.error {
			"The sim run ended early: it did not reach an end time. It was stopped, or no event was left, which " +
				"normally means a deadlock in the network. Exiting ${RunOutcome.TERMINATED_EARLY.exitCode}."
		}
		return RunOutcome.TERMINATED_EARLY
	}

	/**
	 * The engine-liveness watchdog's sink of a headless run (Issues #1485, #1586): the run thread spins and never
	 * reaches the `finally` that stops and joins the dispatcher runtime, so the sink does both, the join bounded as at
	 * a run's end, before it writes the minimal run JSON with the join time-out (as the GUI's abandon does).
	 */
	internal fun headlessEngineStallSink(
		context: SimulationContext,
		name: String
	): (EngineStallReport) -> Unit =
		{ report ->
			val bound = joinBoundOf(context)
			val joinTimeout =
				context.scope.dispatcherRuntimeOrNull()?.let { runtime ->
					runtime.stop()
					if (runtime.join(bound)) null else bound
				}
			DispatcherRunSummaries.persistEngineStall(context.scope, report.simTime, name, joinTimeout)
		}

	/**
	 * The bound of the join of the dispatcher thread at a headless run's end (Issue #1586): the run watchdog's grace
	 * period of the run's settings, the committed default for a context without them
	 * ([WatchdogSettings.joinBoundSeconds]).
	 */
	private fun joinBoundOf(context: SimulationContext): Double =
		WatchdogSettings.joinBoundSeconds(
			(context as? DefaultSimulationContext)?.runHarnessSettings?.watchdog?.graceSeconds
		)

	/**
	 * The `replay <run.json>` mode (Issue #1482): replays the command stream of a recorded LLM run with no dispatcher
	 * thread and compares its railway outcome ([ReplayCommand]). Returns the process exit code: 0 byte-equal,
	 * 1 different, 2 refused (usage, unreadable file, no stream, a corrupt stream, a header mismatch of build, platform
	 * or another field, a run that ended early), 3 stalled ([ENGINE_STALLED_EXIT_CODE]), 4 failed: the replay could
	 * not go on (Issue #1576).
	 *
	 * @param exitAction Ends the process when the replay kernel does not return within the engine-liveness grace
	 *   (Issue #1576 review): only `main` passes [PROCESS_EXIT], as the `sim` and `example` modes do; `null` (the
	 *   default, for in-process callers) never ends the process.
	 */
	fun runReplay(
		args: Array<String>,
		exitAction: ((Int) -> Unit)? = null
	): Int {
		val path =
			args.getOrNull(1) ?: run {
				logger.error { "usage: ${ReplayCommand.USAGE}" }
				return ReplayCommand.EXIT_REFUSED
			}
		val result =
			ReplayCommand(
				exampleRegistry,
				getKoin().get<SimulationContextFactory>(),
				getKoin().get<DispatcherRunConfig>(),
				exitAction
			).run(Path.of(path))
		logger.info { result.message }
		println(result.message)
		return result.exitCode
	}

	/**
	 * Runs an unattended parameter sweep over the headless examples (SP2c.24, Issue #847).
	 *
	 * The mode itself is thin on purpose: it parses flags, loads the grid and hands both to
	 * [AiSweepDriver], which lives in `:dispatcher-agent` next to the run recorder and the
	 * aggregator it drives. The child process's main class is passed in from here rather than
	 * hardcoded there, so `:dispatcher-agent` keeps knowing nothing about `:desktop-ui`.
	 *
	 * ## Exit status
	 *
	 * A sweep whose runs *fail* is a successful measurement of a failing arm — that is precisely
	 * what A4's amended "measured success rate" asks for — so failing runs do not fail the
	 * process. Only a sweep that could not be *performed* (unreadable or invalid grid, bad flags)
	 * exits non-zero. The verdict lives in `report.md`, not in `$?`.
	 *
	 * @param profiles The model profiles the driver checks the grid against, loaded when the driver is built (a
	 *   rule-only and a `--dry-run` grid included); defaults to the shipped ones. A profile set that does not load
	 *   ([IllegalStateException] or [IllegalArgumentException]) is a refused start, exit 2 (Issue #1633). Injectable
	 *   so a test can hand in a broken set.
	 * @return The process exit status: 0 if the sweep ran, 2 if the command line, the grid file or the shipped model
	 *   profiles were rejected, 5 ([PREFLIGHT_FAILED_EXIT_CODE]) if the campaign's LLM preflight failed before run 1
	 *   (Issue #1626).
	 */
	fun runAiSweep(
		args: Array<String>,
		profiles: () -> DispatcherModelProfiles = { DispatcherModelProfiles.shipped }
	): Int {
		val command =
			try {
				AiSweepCommand.parse(args)
			} catch (e: AiSweepUsageException) {
				logger.error { "${e.message}\n${AiSweepCommand.USAGE}" }
				return SWEEP_USAGE_EXIT_CODE
			}

		val grid =
			try {
				SweepGrid.load(command.gridFile).let { loaded ->
					loaded.copy(
						repeat = command.repeatOverride ?: loaded.repeat,
						perRunTimeoutSeconds = command.timeoutOverride ?: loaded.perRunTimeoutSeconds
					)
				}
			} catch (e: SweepGridException) {
				logger.error(e) { "Cannot start sweep: ${e.message}" }
				return SWEEP_USAGE_EXIT_CODE
			} catch (e: IllegalArgumentException) {
				logger.error(e) { "Cannot start sweep: ${e.message}" }
				return SWEEP_USAGE_EXIT_CODE
			}

		val driver =
			try {
				AiSweepDriver(
					store = DefaultRunSnapshotStore(command.outputRoot),
					preflight = OllamaSweepPreflight(),
					profiles = profiles()
				)
			} catch (e: IllegalStateException) {
				// Issue #1633: the shipped model profiles (or the default profile id) do not load.
				logger.error { "Cannot start sweep: ${e.message}" }
				return SWEEP_USAGE_EXIT_CODE
			} catch (e: IllegalArgumentException) {
				logger.error { "Cannot start sweep: ${e.message}" }
				return SWEEP_USAGE_EXIT_CODE
			}

		return try {
			driver.run(
				grid = grid,
				outputRoot = command.outputRoot,
				mainClass = CHILD_MAIN_CLASS,
				dryRun = command.dryRun
			)
			0
		} catch (e: SweepGridException) {
			// Issue #1636: SweepGridCheck refused the grid before the first run, a dry run included.
			logger.error { "Cannot start sweep: ${e.message}" }
			SWEEP_USAGE_EXIT_CODE
		} catch (e: SweepPreflightFailedException) {
			// Issue #1626: the campaign's preflight failed before run 1; the driver logged the message.
			logger.error { "Cannot start sweep: ${e.message}" }
			PREFLIGHT_FAILED_EXIT_CODE
		}
	}

	/**
	 * The outcome of a run that ended early with [earlyEnd]: [RunOutcome.ENGINE_STALLED] (exit code 3) for the run
	 * watchdog's engine-liveness trigger (Issue #1485), [RunOutcome.TERMINATED_EARLY] for every other early end.
	 */
	private fun outcomeOfEarlyEnd(earlyEnd: RunFailureEnd): RunOutcome =
		if (earlyEnd.cause == RunEndCause.ENGINE_STALLED) RunOutcome.ENGINE_STALLED else RunOutcome.TERMINATED_EARLY

	/**
	 * Arms the run watchdog's engine-liveness trigger on [context] for its next run (Issue #1485, ruling R5): the
	 * [config] settings, the minimal run JSON [engineStallSink] and the process [exitAction]. A context that is not
	 * a [DefaultSimulationContext] has no run harness and keeps its own.
	 */
	private fun armEngineWatchdog(
		context: SimulationContext,
		config: DispatcherRunConfig,
		exitAction: ((Int) -> Unit)?,
		engineStallSink: (EngineStallReport) -> Unit
	) {
		val harnessed = context as? DefaultSimulationContext ?: return
		harnessed.runHarnessSettings =
			harnessed.runHarnessSettings.copy(
				watchdog = config.watchdogSettings(),
				engineStallSink = engineStallSink,
				exitAction = exitAction
			)
	}

	/**
	 * Resolves the simulated time to feed into [classifyRun], combining the two independent time
	 * signals available once a headless run finishes (Issue #929).
	 *
	 * [SimulationTimeTracker.lastSimTime] is derived purely from the report-event stream
	 * (TRAIN/NODE events). Queued-but-never-admitted trains are event-less by design, so once the
	 * last moving train finishes, the tracker's value freezes below the requested end time even
	 * though the kDisco kernel's own clock ([SimulationContext.lastRunEndTime]) kept advancing
	 * silently to the real end time. Taking the maximum of the two prevents a short-horizon run
	 * that actually completed from being misclassified as [RunOutcome.TERMINATED_EARLY].
	 *
	 * @param trackerSimTime [SimulationTimeTracker.lastSimTime] after the run finished.
	 * @param contextEndTime [SimulationContext.lastRunEndTime] after the run finished, or `null`
	 *   if the run never actually invoked the kDisco kernel.
	 */
	internal fun resolveReachedSimTime(
		trackerSimTime: Double,
		contextEndTime: Double?
	): Double = maxOf(trackerSimTime, contextEndTime ?: trackerSimTime)

	/**
	 * Classifies a finished headless run into the [RunOutcome] that becomes the process exit code.
	 *
	 * @param reachedSimTime Simulated time the kDisco kernel actually reached.
	 * @param requestedEndTime Horizon asked for on the command line, or `null` when none was given.
	 * @param dispatcherStoppedByFailures `true` when the agent driver abandoned the run after
	 *   persistent cycle failures. This outranks sim-time: the kernel keeps ticking to the horizon
	 *   with nothing dispatching, so the run reaches its end time while having measured nothing.
	 *   Reporting that as [RunOutcome.COMPLETED] would feed the sweep aggregator a passing data
	 *   point for a dispatcher that died -- exactly the silent death #847 exists to surface.
	 */
	internal fun classifyRun(
		reachedSimTime: Double,
		requestedEndTime: Double?,
		dispatcherStoppedByFailures: Boolean = false
	): RunOutcome {
		if (dispatcherStoppedByFailures) {
			logger.error {
				"Dispatcher driver stopped after persistent cycle failures; simulated time reached " +
					"${reachedSimTime}s of a requested ${requestedEndTime}s, but nothing was " +
					"dispatching. Exiting ${RunOutcome.TERMINATED_EARLY.exitCode}."
			}
			return RunOutcome.TERMINATED_EARLY
		}
		if (requestedEndTime == null || requestedEndTime <= 0.0) {
			// Nothing to compare against; the factory would already have rejected a bad argument.
			return RunOutcome.COMPLETED
		}
		val outcome = RunCompletionCheck.evaluate(reachedSimTime, requestedEndTime)
		if (outcome == RunOutcome.TERMINATED_EARLY) {
			logger.error {
				"Simulation terminated early: reached ${reachedSimTime}s of a requested " +
					"${requestedEndTime}s. The kDisco event queue drained before the end time, " +
					"which normally means the network deadlocked. Exiting ${outcome.exitCode}."
			}
		}
		return outcome
	}

	/**
	 * Run a simulation from an XML file with the animated GUI (Issue #189).
	 *
	 * Loads the railway network from [args][1], converts it to a [SimulationContext],
	 * then delegates to [showContextInGui] — the same entry point used by [runExampleGui].
	 * This ensures both XML-based and example-based animated simulations share identical
	 * GUI lifecycle handling (SimulationController, Stop button, EventTimelinePanel).
	 *
	 * **Command Usage:**
	 * ```
	 * java -jar interlockSim.jar simgui [xmlFile]
	 * ./gradlew runExampleGui -PxmlFile=vyhybna.xml
	 * ```
	 *
	 * @param args Command line arguments (expects optional XML file path as args[1])
	 * @param exitAction Ends the process after a failed start, as in [loadGui].
	 */
	fun loadSimWithGui(
		args: Array<String>,
		exitAction: ((Int) -> Unit)? = null
	) {
		try {
			val context = simulationContextOf(args)
			val sourceFile = if (args.size > 1) File(args[1]).canonicalFile else null
			showContextInGui(
				context,
				sourceFile,
				runName = sourceFile?.let(DispatcherRunSummaries::fileRunName),
				exitAction = exitAction,
				recipe = { simulationContextOf(args) }
			)
		} catch (e: Exception) {
			reportGuiStartFailure(layoutStartFailure(args, e), e, exitAction)
		}
	}

	/**
	 * The simulation context of `simgui` [args], with every report type: its first run, or a later Start (R43).
	 * Internal, not private, so a test can check the context it builds (#1616).
	 */
	internal fun simulationContextOf(args: Array<String>): SimulationContext {
		val rawContext = createContext(args)
		val context: SimulationContext =
			when (rawContext) {
				// Defensive: createContext() currently always returns EditingContext via
				// JvmEditingContextFactory, but if a future factory returns SimulationContext
				// directly (mirroring the defensiveness in loadSim()), handle it gracefully.
				is SimulationContext -> {
					rawContext
				}

				is EditingContext -> {
					rawContext.use { editCtx ->
						simulationContextFactory.createContext(editCtx)
					}
				}

				else -> {
					rawContext.close()
					throw ContextCreationException(
						"Unexpected context type: ${rawContext::class.java.name}"
					)
				}
			}
		// Issue #1616's conflict-overlap count rides in FileRunWiring now; a context that is no DefaultSimulationContext
		// gets neither the findings nor the count (the defensive branch above is unreachable for GUI-built contexts).
		FileRunWiring.wire(context, exampleRegistry)
		context.addReportTypes(*ReportType.values())
		return context
	}

	/**
	 * Run a GUI-based animated example (Issue #206).
	 *
	 * This method creates a simulation example and displays it in the animated Frame
	 * with AnimationController, EventTimelinePanel, and ControlPanel.
	 * Delegates to [showContextInGui] — the same entry point used by [loadSimWithGui] —
	 * so both paths share identical GUI lifecycle handling via [SimulationController].
	 *
	 * **Command Usage:**
	 * ```
	 * java -jar interlockSim.jar exampleGui <name> <endTime>
	 * ./gradlew runExampleGui -PexampleName=shuntingLoop -PendTime=60
	 * ./gradlew runExampleGui -PxmlFile=vyhybna.xml
	 * ```
	 *
	 * @param args Command line arguments (expects example name as args[1], endTime as args[2])
	 * @param exitAction Ends the process after a failed start, as in [loadGui].
	 */
	fun runExampleGui(
		args: Array<String>,
		exitAction: ((Int) -> Unit)? = null
	) {
		if (args.size == 1) {
			logger.warn {
				"Available GUI examples: ${exampleRegistry.getAvailableGuiExamples()}\n" +
					EXAMPLE_GUI_USAGE
			}
			return
		}

		val name = args[1]
		val exampleFactory = exampleRegistry.guiExamples[name]

		if (exampleFactory == null) {
			reportGuiStartFailure(unknownExampleFailure(name, exampleRegistry.guiExamples.keys), null, exitAction)
			return
		}

		try {
			val simulationContextFactory = getKoin().get<SimulationContextFactory>()
			// Issue #1585 (R43): the same example with the same arguments, built again for a Start after Stop.
			val recipe =
				RunRecipe {
					exampleFactory(simulationContextFactory, args).also { it.addReportTypes(*ReportType.values()) }
				}
			val context = recipe.build()

			// Reuse the same GUI launch path as loadSimWithGui (no sourceFile for examples).
			// LLM-driven examples get their own window title (Issue #839).
			val appTitle = if (exampleRegistry.usesLlmDispatcher(name)) PROGRAM_LLM_FULL_NAME else null
			showContextInGui(context, appTitle = appTitle, runName = name, exitAction = exitAction, recipe = recipe)
		} catch (e: Exception) {
			reportGuiStartFailure(exampleStartFailure(args, e), e, exitAction)
		}
	}

	/**
	 * Common GUI launch path shared by [loadSimWithGui] and [runExampleGui].
	 *
	 * Schedules on EDT: sets [context] on [Frame], optionally sets the window title from
	 * [sourceFile], shows the frame, and starts the simulation via [Frame.startSimulation]
	 * (which uses [SimulationController] — giving both paths a Stop button and lifecycle
	 * management without a raw background thread).
	 *
	 * The [SimulationContext] is intentionally not closed here; its lifetime is bound to
	 * the GUI window — the close path ([WindowLifecycle.requestClose]) ends in
	 * `System.exit(0)` after the layout save.
	 *
	 * @param context Simulation context to display; must already have report types added.
	 * @param sourceFile Optional XML file to show in the window title (null for built-in examples).
	 * @param appTitle Optional base window title; null keeps [Frame]'s default (Issue #839).
	 * @param runName What the run JSON records as `example` (Issue #1328): the example name, or the
	 *   XML file's [DispatcherRunSummaries.fileRunName]; null records none.
	 * @param exitAction Ends the process when the window cannot open, as in [loadGui].
	 * @param recipe Builds the context again for a Start after Stop (Issue #1585, owner ruling R43).
	 */
	private fun showContextInGui(
		context: SimulationContext,
		sourceFile: File? = null,
		appTitle: String? = null,
		runName: String? = null,
		exitAction: ((Int) -> Unit)? = null,
		recipe: RunRecipe? = null
	) {
		openWindow(exitAction, open = {
			appTitle?.let { frame.appTitle = it }
			frame.setContext(context)
			// Do not update modificationTracker/currentFile in simulation mode:
			// File->Save uses that state to enter editing-only save flow.
			frame.showRunFileName(sourceFile?.name)
			frame.isVisible = true
		}, afterOpen = {
			// Issue #1729 F1: -Dinterlocksim.gui.startPaused=true begins the run paused, to set SEMI_AUTO before row 1.
			frame.simulationController.startPaused = java.lang.Boolean.getBoolean(PROP_GUI_START_PAUSED)
			frame.startSimulation(runName, recipe)
		})
	}
}

// Application metadata constants moved to AppMetadata.kt
// PROGRAM_NAME, PROGRAM_VERSION, and PROGRAM_FULL_NAME are now defined in AppMetadata.kt

private const val MSG_CONTEXT_CREATION_FAILED = "Context creation failed"

/** The JVM property that makes `exampleGui` and `simgui` begin the run paused (Issue #1729 F1). */
internal const val PROP_GUI_START_PAUSED: String = "interlocksim.gui.startPaused"

/**
 * Main class the sweep driver launches each child run with (Issue #847).
 *
 * A string rather than a class reference because it is handed to `:dispatcher-agent`, which must
 * not depend on `:desktop-ui`; Kotlin compiles top-level `main` in `Main.kt` into `MainKt`.
 */
private const val CHILD_MAIN_CLASS = "cz.vutbr.fit.interlockSim.MainKt"

/** Exit status when `aiSweep` was invoked incorrectly or its grid file could not be used. */
private const val SWEEP_USAGE_EXIT_CODE = 2

/** The `sim` and `example` outcomes that end the process with their exit code (Issues #847, #1485, #1626, #1988). */
private val EXITING_OUTCOMES =
	setOf(RunOutcome.TERMINATED_EARLY, RunOutcome.ENGINE_STALLED, RunOutcome.PREFLIGHT_FAILED)

/** Ends the process through [exit] when [outcome] is one of [EXITING_OUTCOMES]. */
internal fun exitOnFailedRun(
	outcome: RunOutcome,
	exit: (Int) -> Unit
) {
	if (outcome in EXITING_OUTCOMES) exit(outcome.exitCode)
}

/**
 * The process exit: the GUI modes call it after a failed start (Issue #1963), and the headless modes install it as the
 * run watchdog's exit action (Issue #1485): `exitProcess`, which delegates to `System.exit` and still runs the Koin
 * shutdown hook.
 */
internal val PROCESS_EXIT: (Int) -> Unit = { code -> exitProcess(code) }

/**
 * Parses the command mode from the argument list.
 *
 * Returns the first argument if it is a recognized mode string, or `null` if the
 * argument list is empty or the first argument is unrecognized. This pure function
 * can be tested without triggering any DI, context creation, or GUI code.
 *
 * @param args Command line arguments
 * @return One of "sim", "simgui", "edit", "example", "exampleGui", "aiSweep", "replay", or `null`
 */
internal fun parseMode(args: Array<String>): String? {
	if (args.isEmpty()) return null
	return args[0].takeIf { it in VALID_MODES }
}

private val VALID_MODES = setOf("sim", "simgui", "edit", "example", "exampleGui", "aiSweep", "replay")

/**
 * Silences Koog's own internal error-level logging of a timed-out/cancelled LLM run (Issue #1058).
 *
 * `ai.koog.agents.core.agent.AIAgentRunSessionImpl` logs `"Execution exception reported by
 * server!"` at ERROR with the full stack trace whenever the agent's run coroutine is cancelled —
 * including every ordinary [KoogAgentPlanAdapter][cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter]
 * inference timeout, which `KoogAgentPlanAdapter` already handles and logs concisely at `warn`.
 * Under sustained LLM slowness this floods the log with a duplicate full trace on every tick.
 *
 * This is Koog's own logger, not our code, so it cannot be caught in a `try`/`catch` — only
 * silencing the logger itself works. `ERROR` is the highest ordinary Logback level, so only `OFF`
 * suppresses it; this also silences any other error Koog logs from that package, which is the
 * accepted tradeoff (our own adapter still logs every fallback it takes).
 */
private fun silenceKoogInternalErrorLogging() {
	(LoggerFactory.getLogger("ai.koog.agents.core.agent") as? ch.qos.logback.classic.Logger)
		?.level = ch.qos.logback.classic.Level.OFF
}

/**
 * @param args
 */
fun main(args: Array<String>) {
	runMain(args, PROCESS_EXIT)
}

/**
 * [main] with the process exit injected: a test records the code instead of ending its JVM (Issue #2015).
 */
internal fun runMain(
	args: Array<String>,
	exit: (Int) -> Unit
) {
	silenceKoogInternalErrorLogging()

	// Initialize Koin dependency injection framework with interlockSim module
	startKoin {
		modules(interlockSimModule)
	}

	// Load GUI module (includes Main coordinator and Frame)
	// Note: Main is always needed for all modes (sim/edit/example)
	// Frame is only created lazily when actually needed (edit mode)
	getKoin().loadModules(listOf(guiModule, windowLayoutModule))

	// Add shutdown hook to clean up Koin when JVM exits
	Runtime.getRuntime().addShutdownHook(
		Thread {
			try {
				stopKoin()
			} catch (e: Exception) {
				logger.debug(e) { "Koin shutdown failed" }
			}
		}
	)

	val main = getKoin().get<Main>()
	when (parseMode(args)) {
		"sim" -> {
			// An engine stall is ended by the run watchdog's exit action inside loadSim, which halts the process there;
			// this call maps the failing outcomes a returned loadSim still holds (Issue #1988).
			val outcome = main.loadSim(args, exit)
			// Issue #2015 (owner ruling): also a `sim` that never started (a setup error) exits non-zero. Only here:
			// `example` keeps exit code 0 for its usage errors.
			if (outcome == RunOutcome.NOT_STARTED) exit(outcome.exitCode) else exitOnFailedRun(outcome, exit)
		}

		"simgui" -> {
			main.loadSimWithGui(args, exit)
		}

		// Issue #847 round 3 (PR #891 defect C): a headless example that stopped short of its
		// requested end time — the signature of a deadlock — must not exit 0. #847's unattended
		// sweep decides from the exit status alone whether a run is a valid data point.
		//
		// TERMINATED_EARLY *only*, deliberately narrow. A completed run returns normally exactly as
		// it did before; so does every usage-error path (NOT_STARTED), which already prints its own
		// diagnosis and whose exit status nothing depends on. Exiting on those too would change the
		// behaviour of `main(arrayOf("example"))` — which MainArgumentParsingTest calls in-process —
		// from "print usage" to "kill the JVM", and would tear down still-live non-daemon threads
		// that currently keep a healthy process up.
		//
		// On a deadlocked run that teardown is exactly what is wanted: the agent-driver thread would
		// otherwise hang the process indefinitely. exitProcess still runs the Koin shutdown hook
		// registered above — it delegates to System.exit and is not a Runtime.halt.
		//
		// Headless `example` mode only. The GUI modes exit with 2 when no window could open (Issue #1963).
		// Note this makes `./gradlew :desktop-ui:runExample` (a JavaExec task) fail on such a run.
		"example" -> {
			val outcome = main.runExample(args, exit)
			// Issue #1072: one-shot headless process — close the shared Ollama/Koog executor
			// after the run so daemon workers do not outlive main. GUI mode leaves it open
			// until the window closes (see WindowLifecycle.requestClose).
			DispatcherRunLifecycle.closeSharedOllamaExecutor()
			// Issue #1485: a run the engine-liveness trigger of the run watchdog ended exits 3 the same way; Issue #1626:
			// a failed LLM run preflight exits 5.
			exitOnFailedRun(outcome, exit)
		}

		"exampleGui" -> {
			main.runExampleGui(args, exit)
		}

		// Issue #847 (SP2c.24): unattended parameter sweep. Non-zero exit means the sweep could
		// not be performed at all — never that its runs failed, which is a measurement result.
		"aiSweep" -> {
			main.runAiSweep(args).takeIf { it != 0 }?.let { exit(it) }
		}

		// Issue #1482: replay the command stream of a recorded LLM run; 0 byte-equal, 1 different, 2 refused,
		// 3 stalled (also from the guard's [PROCESS_EXIT] on a kernel that never returns, Issue #1576 review),
		// 4 failed (Issue #1576).
		"replay" -> {
			exit(main.runReplay(args, exit))
		}

		"edit" -> {
			main.loadGui(args, exit)
		}

		else -> {
			logger.error {
				"usage: <java> cz.vutbr.fit.interlockSim.Main (sim|simgui|edit|example|exampleGui) [file]\n" +
					"\tsim [file]        - Run simulation from XML file\n" +
					"\tsimgui [file]     - Run simulation from XML file with animated GUI\n" +
					"\tedit [file]       - Launch graphical editor\n" +
					"\texample <name> <endTime> - Run console-based example\n" +
					"\t    (with -D${DispatcherRunConfig.PROP_RUNS_ROOT}=<dir> it writes its run JSON under <dir>)\n" +
					"\texampleGui <name> <endTime> - Run GUI-based animated example\n" +
					"\t${ReplayCommand.USAGE}"
			}
		}
	}
}
