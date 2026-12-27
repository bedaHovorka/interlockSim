/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.exceptions.EngineStalledException
import cz.vutbr.fit.interlockSim.exceptions.runFailureOf
import kotlin.system.exitProcess

/**
 * Arms the run watchdog's engine-liveness trigger on [ctx] (Issue #1485, ruling R4 and R8): `:fast-sim` keeps the
 * `:core` [cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings.DEFAULT] values of its run harness and adds
 * the process exit and, with [persistence], the minimal run JSON a run gets that does not return within the grace
 * period. The clock and the ticker of the harness are kept (a test seam).
 *
 * @param exitAction Ends the process; `null` (the default, for tests) never does. Only the CLI entry points pass
 *   [NATIVE_PROCESS_EXIT].
 */
internal fun armEngineWatchdog(
	ctx: DefaultSimulationContext,
	persistence: RunRecordPersistence?,
	exitAction: ((Int) -> Unit)? = null
) {
	ctx.runHarnessSettings =
		ctx.runHarnessSettings.copy(
			engineStallSink = { report -> persistence?.let { writeStalledRun(it, ctx, report.simTime) } },
			exitAction = exitAction
		)
}

/** The process exit the CLI entry points install as the run watchdog's exit action (Issue #1485). */
internal val NATIVE_PROCESS_EXIT: (Int) -> Unit = { code -> exitProcess(code) }

/** Writes the minimal run JSON of a stalled run and reports it on stderr; a write failure is only reported. */
private fun writeStalledRun(
	persistence: RunRecordPersistence,
	env: SimulationEnvironment,
	simTime: Double
) {
	try {
		val path = persistence.persistEngineStall(env, simTime)
		eprintln(if (path != null) "Run record written: $path" else "Run record not written: the run's own record came first")
	} catch (e: IllegalStateException) {
		eprintln("Error: run record not written: ${e.message ?: e::class.simpleName}")
	}
}

/**
 * [ENGINE_STALLED_EXIT_CODE] when the run watchdog's engine-liveness trigger ended the run ([failure] is, or
 * carries, an [EngineStalledException]; Issue #1485), also when the cancelled run returned within the grace period;
 * `null` otherwise.
 */
internal fun engineStalledExitCode(failure: Exception): Int? =
	if (runFailureOf(failure) is EngineStalledException) ENGINE_STALLED_EXIT_CODE else null
