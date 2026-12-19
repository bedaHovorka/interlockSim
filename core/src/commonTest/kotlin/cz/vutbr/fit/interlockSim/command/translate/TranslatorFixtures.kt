/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): the value world the translator tests plan on.
 */
package cz.vutbr.fit.interlockSim.command.translate

import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.SwitchSetting
import cz.vutbr.fit.interlockSim.ports.TimetableReading
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation

/**
 * A small station as values only (no context): InOuts `A` and `B`, signals `S1`, `S2`, `S3`.
 *
 * - `A -> S1`: one entry route (`A-S1`).
 * - `S1 -> S2`: four routes, listed in search order `d, b, a, c` so that key order differs from it.
 * - `S1 -> S3`: one route through the station track `k3`.
 * - `S2 -> B` and `S3 -> B`: one route each.
 *
 * Trains of [snapshot]: `T1` stands at `S1` and holds nothing; `T2` holds `R1` (`S2 -> B`, not entered);
 * `T3` holds `R3` (`S3 -> B`, entered); `T4` waits queued at `A`.
 */
internal object TranslatorFixtures {
	const val TICK: Long = 5L

	fun entry(
		from: String,
		to: String,
		key: String,
		sections: List<String>,
		switches: List<SwitchSetting> = emptyList(),
		stationTrack: String? = null
	) = RouteTableEntry(from, to, key, sections, emptyList(), switches, emptyList(), stationTrack)

	val s1ToS2a = entry("S1", "S2", "S1-S2a", listOf("a1", "a2"), listOf(SwitchSetting("v1", RailSwitch.Conf.MAIN)))
	val s1ToS2b = entry("S1", "S2", "S1-S2b", listOf("b1", "b2"), listOf(SwitchSetting("v1", RailSwitch.Conf.BRANCH)))
	val s1ToS2c = entry("S1", "S2", "S1-S2c", listOf("c1", "c2"))
	val s1ToS2d = entry("S1", "S2", "S1-S2d", listOf("d1", "d2"))
	val s1ToS3 = entry("S1", "S3", "S1-S3", listOf("k3s"), stationTrack = "k3")
	val aToS1 = entry("A", "S1", "A-S1", listOf("e1"))
	val s2ToB = entry("S2", "B", "S2-B", listOf("x1"))
	val s3ToB = entry("S3", "B", "S3-B", listOf("y1"))

	val routeTable: RouteTable =
		RouteTable(
			routes =
				mapOf(
					RoutePair("A", "S1") to RouteLookup.Found(listOf(aToS1)),
					RoutePair("S1", "S2") to RouteLookup.Found(listOf(s1ToS2d, s1ToS2b, s1ToS2a, s1ToS2c)),
					RoutePair("S1", "S3") to RouteLookup.Found(listOf(s1ToS3)),
					RoutePair("S2", "B") to RouteLookup.Found(listOf(s2ToB)),
					RoutePair("S3", "B") to RouteLookup.Found(listOf(s3ToB))
				),
			throughRoutes =
				mapOf(
					RoutePair("A", "B") to RouteLookup.NoRoute,
					RoutePair("B", "A") to RouteLookup.NoRoute
				)
		)

	fun perception(
		train: String,
		signalAhead: String?,
		velocity: Double = 0.0,
		frontSection: String? = "f-$train"
	) = TrainPerceptionReading(
		trainId = train,
		signalAheadName = signalAhead,
		signalAheadAspect = null,
		distanceToSignalAheadMetres = 0.0,
		currentSpeedLimitMps = 0.0,
		velocity = velocity,
		acceleration = 0.0,
		totalDistance = 0.0,
		frontSectionName = frontSection,
		destinationInOutName = "B",
		scheduledArrivalTime = 0.0,
		isDwelling = false
	)

	val r1 = RouteReading("R1", "T2", "S2", "B", listOf("x1"), entered = false)
	val r3 = RouteReading("R3", "T3", "S3", "B", listOf("y1"), entered = true)

	fun snapshot(
		tick: Long = TICK,
		routes: List<RouteReading> = listOf(r1, r3),
		perceptions: List<TrainPerceptionReading> =
			listOf(perception("T1", "S1"), perception("T2", "S2"), perception("T3", "B", velocity = 5.0)),
		plannedStopPendingTrains: List<String> = emptyList()
	): DispatchLoopSnapshot =
		DispatchLoopSnapshot(
			queuedTrains = listOf(QueuedTrainObservation("T4", destinationInOutName = "B", entryInOutName = "A")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList(),
			tick = tick,
			snapshot =
				SimulationSnapshot(
					simTime = tick * 2.0,
					semaphores = emptyList(),
					blocks = emptyList(),
					trainPositions = emptyList(),
					timetables = perceptions.map { TimetableReading(it.trainId, "A", "B", 0.0, 0.0) },
					trainPerceptions = perceptions,
					routes = routes
				),
			plannedStopPendingTrains = plannedStopPendingTrains
		)
}
