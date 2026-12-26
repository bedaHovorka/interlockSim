/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.sweep.abortedSnapshot

/**
 * The minimal run JSON of a run the engine-liveness trigger of the run watchdog ended and that did not return
 * within the grace period (Issue #1485, trigger 1; owner ruling): the guard writes it from its own thread while
 * the simulation thread still spins, so it carries only what is safe to read there.
 *
 * - the end cause [RunEndCause.ENGINE_STALLED];
 * - the run identity: [runId], [arm], [params], [commandSource] and the running JVM's version (Issue #1823);
 * - the railway figures of the latest metrics snapshot ([railwayOutcome], partial), with the simulated time at
 *   which simulated time stopped, [simTime], as its end time (end time not reached);
 * - the watchdog's one act: `actionsByAuthor[WATCHDOG] = 1` and `countedAutomatics[WATCHDOG_STOP] = 1`, the same
 *   two keys `DefaultDispatcherRunRecorder.finish` writes for a watchdog end cause.
 *
 * Every other counter is zero and every other figure absent, as in a run the sweep records for a child that died
 * (`abortedSnapshot`); the run is never clean.
 */
fun engineStalledSnapshot(
	runId: String,
	arm: DispatcherArm,
	params: RunParameters,
	simTime: Double,
	railwayOutcome: RailwayOutcome,
	commandSource: CommandSource? = null
): DispatcherRunSnapshot {
	val aborted = abortedSnapshot(runId, arm, params, RunEndCause.ENGINE_STALLED)
	return aborted.copy(
		actionsByAuthor = aborted.actionsByAuthor + (ActionAuthor.WATCHDOG.name to 1L),
		countedAutomatics = mapOf(CountedAutomatic.WATCHDOG_STOP.name to 1L),
		railwayOutcome =
			railwayOutcome.copy(endTime = simTime, endTimeReached = false, simulationSeconds = simTime),
		commandSource = commandSource ?: aborted.commandSource,
		javaRuntimeVersion = currentJavaRuntimeVersion()
	)
}
