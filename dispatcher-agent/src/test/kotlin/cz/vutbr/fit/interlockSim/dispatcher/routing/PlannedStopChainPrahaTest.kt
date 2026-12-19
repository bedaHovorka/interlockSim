/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.Test

/**
 * The planned-stop chain rule on the Praha Station variant (#1678 chain ruling of the traffic-simulation-expert,
 * 2026-12-15), on live planning snapshots of a planned run: no `set_route` of a queued (stop-pending) planned train,
 * to any target and with any first route as `via`, is planned past its first station-track route, which would set
 * the departure route together with the entry route. After the ready second `set_route` to the exit is planned from
 * the departure signal. On Praha the ruling's `TRAIN_DWELLING` refusal is not reached for a queued train: from each
 * first route several ways lead on, so a chain past a station track is refused `AMBIGUOUS_TARGET` first (the
 * ambiguity checks come before the planned-stop check); the refusal itself is pinned by
 * `MultiRouteSetRouteChainPlannedStopTest`.
 *
 * The ruling names the 16-train level, which is not on this row; the first trains of the peak timetable start queued
 * in the same way. The synchronous rule dispatcher moves the trains (R44: it sends no V2 command); a sampler
 * translates the call against the published snapshot and the route table at every control step, before the
 * dispatcher acts. No model is called (R51).
 */
class PlannedStopChainPrahaTest : DispatcherKoinTestBase() {
	/** What one translation of `set_route(train, exit, via)` gave. */
	private sealed interface Result {
		data class Planned(
			val routeKeys: List<String?>
		) : Result

		data class Refused(
			val code: DenialCode
		) : Result
	}

	@Test
	fun `no set_route of a queued planned train runs past its station track and the exit is planned once ready`() {
		val context = loadNetworkContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML).tracked()
		context.getInOuts()
		val plan = PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains.take(2), ArrivalDisturbance.None) }
		val loop = ShuntingLoop(context, END_TIME, plannedArrivals = plan)
		wireSynchronousDispatcher(context, loop)
		val routeTable = buildRouteTable(context)
		val entries = routeTable.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
		val stationTrackKeys = entries.filter { it.stationTrackName != null }.mapNotNull { it.routeKey }.toSet()
		val targets = entries.map { it.toName }.distinct()
		val queuedResults = mutableListOf<Result>()
		val readyResults = mutableListOf<Result>()
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		loop.controlStepListener =
			ControlStepListener {
				val snapshot = loop.latestDispatchLoopSnapshot()
				snapshot.queuedTrains.forEach { queued ->
					targets.forEach { target ->
						queuedResults += results(snapshot, routeTable, queued.trainId, target, queued.entryInOutName)
					}
				}
				loop.getApprovedTrains().forEach { train ->
					val ready = train.plannedReadySecond
					val perception = snapshot.snapshot.trainPerception(train.name)
					val standsReady = ready != null && snapshot.snapshot.simTime >= ready && perception?.velocity == 0.0
					if (perception != null && standsReady) {
						readyResults +=
							results(snapshot, routeTable, train.name, train.timetableDestinationName, perception.signalAheadName)
					}
				}
				dispatcherStep.onControlStep()
			}
		context.setMainProcess(loop)

		context.run()

		// A planned chain of a queued (stop-pending) train has no route after its first station-track route.
		val throughRoutes =
			queuedResults.filterIsInstance<Result.Planned>().filter { planned ->
				val firstStop = planned.routeKeys.indexOfFirst { it in stationTrackKeys }
				firstStop >= 0 && firstStop < planned.routeKeys.lastIndex
			}
		assertThat(stationTrackKeys.isNotEmpty(), name = "the table has station-track routes").isTrue()
		assertThat(
			queuedResults.any { it is Result.Planned && it.routeKeys.size > 1 },
			name = "a multi-route chain planned for a queued train"
		).isTrue()
		assertThat(throughRoutes, name = "through routes planned for a queued train").isEmpty()
		assertThat(readyResults.any { it is Result.Planned }, name = "planned after the ready second in $readyResults")
			.isTrue()
	}

	/**
	 * The translations of `set_route(train, exit)` without `via` and with `via` set to the key alias of each route
	 * that starts at [origin].
	 */
	private fun results(
		snapshot: DispatchLoopSnapshot,
		routeTable: RouteTable,
		train: String,
		exit: String,
		origin: String?
	): List<Result> {
		val aliases =
			routeTable.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.filter { it.fromName == origin }
				.mapNotNull { it.routeKey }
				.distinct()
				.map { routeTable.aliasOf(it) }
		return (listOf(null) + aliases).map { via ->
			val translation =
				CommandTranslator.translate(
					snapshot,
					routeTable,
					listOf(HighLevelCommand.SetRoute(train, exit, via)),
					ActionAuthor.LLM,
					cycleId = snapshot.tick
				)
			translation.refusals.singleOrNull()?.let { Result.Refused(it.denial.code) }
				?: Result.Planned(
					translation.batch.commands
						.filterIsInstance<LowLevelCommand.SetRoute>()
						.map { it.routeKey }
				)
		}
	}

	private companion object {
		const val END_TIME = 1800L
	}
}
