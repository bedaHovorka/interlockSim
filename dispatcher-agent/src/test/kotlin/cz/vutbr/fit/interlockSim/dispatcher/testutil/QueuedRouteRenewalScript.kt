/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.testutil.GeneratedTrains
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner

/**
 * A rule-driven script on `shuntingLoop` (`vyhybna.xml`) for the route renewal of Issue #1589: a queued train (not
 * held, not in a dwell) with a route set ahead of it that it never uses. The second generated train, still queued,
 * gets its route `A -> doB1` at [RESERVE_TICK] and is never admitted. The route starts at its entry InOut `A`,
 * the only origin a queued train may use (Issue #1657). Every [renewEveryTicks] control ticks
 * (2 simulated seconds each) the script renews that route by its id, as the snapshot's `routes` facet shows it;
 * `null` never renews.
 *
 * With [firstTrainRuns] the script first admits the first generated train and routes it `zB -> doA1 -> A` at the
 * ticks of `ScriptedPlannerScripts.shuntingLoopTwoTrains`, so it leaves by `A` before the waiting route is set (the
 * passing loop has one track at each end, so the two routes cannot be set at once).
 *
 * The script counts what it emitted: [renewalsEmitted], and [setAtSimTime], the simulated second of the control step
 * that set the waiting route (inline, O = N = D, so the route is set at that second).
 */
class QueuedRouteRenewalScript(
	name: String,
	private val renewEveryTicks: Long?,
	private val firstTrainRuns: Boolean
) {
	/** Renewals the script handed in. */
	var renewalsEmitted: Int = 0
		private set

	/** The simulated second the waiting route was set; `NaN` before [RESERVE_TICK]. */
	var setAtSimTime: Double = Double.NaN
		private set

	/** The planner to run. */
	val planner: ScriptedPlanner = ScriptedPlanner.ruleDriven(name, ::commandsAt)

	private fun commandsAt(
		observation: DispatchLoopSnapshot,
		trains: GeneratedTrains
	): List<HighLevelCommand> {
		val tick = observation.tick
		return when {
			tick == RESERVE_TICK -> {
				setAtSimTime = observation.snapshot.simTime
				listOf(HighLevelCommand.ReservePath(trains.nameOf(WAITING_TRAIN), "A", "doB1"))
			}

			isRenewalTick(tick) -> {
				renewal(observation, trains)
			}

			else -> {
				firstTrain(tick, trains)
			}
		}
	}

	private fun firstTrain(
		tick: Long,
		trains: GeneratedTrains
	): List<HighLevelCommand> {
		if (!firstTrainRuns) return emptyList()
		return when (tick) {
			2L -> listOf(HighLevelCommand.ApproveTrain(trains.nameOf(1)))
			3L -> listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "zB", "doA1"))
			7L -> listOf(HighLevelCommand.ReservePath(trains.nameOf(1), "doA1", "A"))
			else -> emptyList()
		}
	}

	private fun isRenewalTick(tick: Long): Boolean {
		val every = renewEveryTicks ?: return false
		return tick > RESERVE_TICK && (tick - RESERVE_TICK) % every == 0L
	}

	private fun renewal(
		observation: DispatchLoopSnapshot,
		trains: GeneratedTrains
	): List<HighLevelCommand> {
		val train = trains.nameOf(WAITING_TRAIN)
		val route = observation.snapshot.routes.firstOrNull { it.trainId == train } ?: return emptyList()
		renewalsEmitted++
		return listOf(HighLevelCommand.RenewRoute(route.routeId))
	}

	companion object {
		/** The control tick the waiting route is set at: the first train has left the loop by then. */
		const val RESERVE_TICK: Long = 28L

		/** The generation ordinal of the waiting train. */
		const val WAITING_TRAIN: Int = 2
	}
}
