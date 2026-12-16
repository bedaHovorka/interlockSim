/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import kotlin.concurrent.Volatile

/**
 * The holder of the [TrainPlan] of one simulation context (Issue #1644; kotlin-tech-lead ruling, 2026-12-12: its own
 * value, not a field of the [RouteTable] holder). Bound `scoped` in the context scope, never `single`.
 *
 * Wiring calls [install] once, on the thread that builds the context, before `run()` and before any dispatcher or
 * routing thread starts; the readers (the routing package and the inline arms) then read [plan] and [rowOf] from any
 * thread. A context whose wiring installs nothing reads [TrainPlan.EMPTY].
 *
 * The key of a row is the timetable train number, never a parse of the run-local train name (ruling of the
 * traffic-simulation-expert and the railway-civil-engineer, 2026-12-12): the install's `trainNumberOf` maps a train
 * name of the planning snapshot to that number (`ShuntingLoop.plannedTrainNumberOf`).
 */
class TrainPlanHolder {
	private class Installed(
		val plan: TrainPlan,
		val trainNumberOf: (String) -> Int?
	)

	@Volatile
	private var installed: Installed? = null

	/** The installed plan, or [TrainPlan.EMPTY] when wiring installed none. The same instance on every read. */
	val plan: TrainPlan get() = installed?.plan ?: TrainPlan.EMPTY

	/**
	 * Installs [plan], with [trainNumberOf] mapping a train name of the planning snapshot to its timetable number.
	 *
	 * @throws IllegalStateException when this context already has a plan installed
	 */
	fun install(
		plan: TrainPlan,
		trainNumberOf: (String) -> Int?
	) {
		check(installed == null) { "The train plan of this simulation context is already installed" }
		installed = Installed(plan, trainNumberOf)
	}

	/** The plan row of the train named [trainName] in the planning snapshot, or `null` when it has none. */
	fun rowOf(trainName: String): PlannedTrainReading? {
		val current = installed ?: return null
		return current.trainNumberOf(trainName)?.let(current.plan::rowOf)
	}
}
