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

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.currentJavaRuntimeVersion
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.persistence.RecordedRun
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.persistence.StalledRun
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

private val logger = KotlinLogging.logger {}

/**
 * The run JSON of the JVM `sim` mode (Issue #1625, owner ruling R39): written through `:core`'s
 * [RunRecordJsonWriter], the writer of every run without a dispatcher agent, so the run is filed with command source
 * `NONE` (no dispatcher wired) and `CleanRunRule` judges none of it.
 *
 * Chosen the way the `example` mode chooses its own file (qa-engineer open point 2 of #1625):
 * - **folder**: [DispatcherRunConfig.runsRoot] (`-Dinterlocksim.dispatcher.runsRoot`, or the run's scope), else the
 *   example mode's default [DefaultRunSnapshotStore.DEFAULT_ROOT] (`build/reports/dispatcher-runs`), then the arm
 *   folder `no_dispatcher/`;
 * - **file name**: `<yyyyMMdd-HHmmss>-<run id>.json`, the run id from [DispatcherRunConfig.runId] or a fresh UUID;
 * - **example**: [runName], `sim-` and the XML file's name with its extension, as the native `fast-sim` files a
 *   `sim` run (`simRunName`).
 *
 * Unlike a no-dispatcher `example` run, a `sim` run writes its JSON without a runs root set: R39 makes the `sim` mode
 * write one, and a user-launched failed run must show its FATAL in its own record.
 *
 * **One file per run.** A run the engine-liveness trigger cancelled and that spins past the grace period never reaches
 * its `finally`, and `main`'s exit action ends the process right after the guard's sink: the sink writes the minimal
 * `ENGINE_STALLED` run JSON ([persistEngineStall]). The sink and the run's own write ([persist]) take one claim per
 * run ([WriteClaim]), so a run that returns after the sink wrote writes no second file.
 *
 * The end cause is the run's one end cause of #1586 ([DefaultSimulationContext.runEnd]); the `sim` mode has no
 * horizon argument, so a run that stopped before its main loop reached its end time is written `TERMINATED_EARLY`
 * through [RecordedRun.endedEarly], not judged by time.
 */
internal object SimRunPersistence {
	private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

	/** The runs root of a `sim` run under [config]. */
	fun runsRootOf(config: DispatcherRunConfig): String =
		config.runsRoot ?: DefaultRunSnapshotStore.DEFAULT_ROOT.toString()

	/** The run name of the XML file at [path]: `sim-` and its name with its extension; `null` without a file. */
	fun runName(path: String?): String? = path?.let { "sim-${File(it).name}" }

	/** The one write of a run: whichever of [persist] and [persistEngineStall] takes it first writes. */
	class WriteClaim {
		private val claimed = AtomicBoolean(false)

		/** Takes the claim; `false` when the run's other writer already took it. */
		fun take(): Boolean = claimed.compareAndSet(false, true)
	}

	/**
	 * Writes the run JSON of [context]'s ended run, unless the engine-stall sink took [claim] first. Never throws: a
	 * run with no run record (its run end never came) writes nothing, and any failure while building or writing the
	 * record is logged -- it runs in the `finally` of the run, so a throw here would replace the run's own failure.
	 *
	 * @return the path written, or `null`.
	 */
	@Suppress("TooGenericExceptionCaught") // logged, never rethrown: the run's own outcome or failure must not be masked
	fun persist(
		context: SimulationContext,
		runName: String?,
		claim: WriteClaim = WriteClaim()
	): String? =
		try {
			recordedRun(context, runName)?.let { (run, runsRoot) ->
				if (claim.take()) {
					RunRecordJsonWriter.write(runsRoot, run, LocalDateTime.now().format(TIMESTAMP)).also {
						logger.info { "Sim run JSON written to $it" }
					}
				} else {
					logger.info { "The sim run's minimal engine-stall JSON was written first; no second run JSON" }
					null
				}
			}
		} catch (e: Exception) {
			logger.error(e) { "Failed to write the sim run JSON" }
			null
		}

	/**
	 * The engine-liveness watchdog's sink of a `sim` run (Issue #1625 review): writes the minimal `ENGINE_STALLED` run
	 * JSON of [context]'s run, stalled at [simTime], unless the run's own write took [claim] first. Called on the
	 * guard's thread while the simulation thread still spins, so it reads only the thread-safe latest metrics
	 * snapshot, the run's configuration and the FATAL capture's [RunFatalCapture.snapshot]. Never throws.
	 *
	 * @return the path written, or `null`.
	 */
	@Suppress("TooGenericExceptionCaught") // logged: the guard must still end the process after the sink
	fun persistEngineStall(
		context: SimulationContext,
		runName: String?,
		simTime: Double,
		claim: WriteClaim
	): String? =
		try {
			if (claim.take()) {
				val config = context.scope.getOrNull<DispatcherRunConfig>() ?: DispatcherRunConfig.fromProperties()
				val metrics = context.getMetricsServices().getMetricsCollectionService()
				val fatal = RunFatalCapture.of(context.scope)?.snapshot()
				val run =
					StalledRun(
						runId = config.runId ?: RunRecordJsonWriter.newRunId(),
						example = runName,
						simTime = simTime,
						latest = metrics.latestSnapshot(),
						capacityShownToDispatcher = metrics.capacityShownToDispatcher(),
						capturedFatalSimExceptionCount = fatal?.count,
						capturedFatalSimExceptionFirstMessage = fatal?.firstMessage,
						javaRuntimeVersion = currentJavaRuntimeVersion()
					)
				RunRecordJsonWriter
					.writeEngineStalled(runsRootOf(config), run, LocalDateTime.now().format(TIMESTAMP))
					.also { logger.info { "Sim run minimal engine-stall JSON written to $it" } }
			} else {
				null
			}
		} catch (e: Exception) {
			logger.error(e) { "Failed to write the sim run's minimal engine-stall JSON" }
			null
		}

	/**
	 * The recorded run of [context] and its runs root; `null` when the run has no run record.
	 *
	 * A run ended by a failure none of the specific causes names, or one that stopped before its main loop reached
	 * its end time (since #1724, an `errorStop` records its own error, which no specific cause names), is
	 * [RecordedRun.endedEarly]: without a horizon the writer could not tell it from a natural end.
	 */
	private fun recordedRun(
		context: SimulationContext,
		runName: String?
	): Pair<RecordedRun, String>? {
		val record = context.getMetricsServices().getRunRecordSource().runRecord()
		if (record == null) {
			logger.warn { "The sim run ended without a run record; it writes no run JSON" }
			return null
		}
		val config = context.scope.getOrNull<DispatcherRunConfig>() ?: DispatcherRunConfig.fromProperties()
		val failure = (context as? DefaultSimulationContext)?.runEnd?.value?.failure
		val fatal = RunFatalCapture.of(context.scope)?.snapshot()
		val run =
			RecordedRun(
				record = record,
				runId = config.runId ?: RunRecordJsonWriter.newRunId(),
				example = runName,
				requestedEndTime = null,
				processFailure = (failure as? ProcessFailedException)?.processFailure,
				engineRetryBound = failure is EngineRetryBoundException,
				watchdogStop = (failure as? WatchdogStopException)?.stopCause,
				capturedFatalSimExceptionCount = fatal?.count,
				capturedFatalSimExceptionFirstMessage = fatal?.firstMessage,
				endedEarly = failure != null || !record.endTimeReached,
				javaRuntimeVersion = currentJavaRuntimeVersion()
			)
		return run to runsRootOf(config)
	}
}
