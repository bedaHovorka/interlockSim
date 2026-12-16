/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.3/SP13.4 (Issues #1591, #1643): one run of a Praha timetable control-arm golden.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.PrahaPeakControlArmGoldenTest.PeakOutcome
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.PlannedTrain
import org.koin.test.KoinTest
import org.koin.test.get
import java.nio.file.Path

/**
 * Runs the rule-based control arm [example] with [traffic] on the Praha Station variant through
 * [Main.runExampleContext] to [horizon] s, with [runsRoot] as the runs root, and reads its [PeakOutcome] from the run
 * JSON and the loop (Issue #1591; shared with the 16-train level golden of Issue #1643). [label] names the run in a
 * failure message.
 */
internal fun KoinTest.runPrahaControlArm(
	example: String,
	traffic: ExampleRegistry.LoopTraffic,
	horizon: String,
	runsRoot: Path,
	label: String
): Pair<PeakOutcome, DispatcherRunSnapshot> {
	val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
	System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
	val loop =
		try {
			val context =
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, horizon),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					traffic
				) as DefaultSimulationContext
			val loop = context.mainProcess as ShuntingLoop
			get<Main>().runExampleContext(context, horizon.toDouble(), example)
			loop
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
	val snapshot = DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
	val railway = snapshot.railwayOutcome

	fun figure(
		value: Long?,
		field: String
	): Long = checkNotNull(value) { "$label: $field missing from the run JSON" }
	val exited = figure(railway.trainsExited, "trainsExited")
	val outcome =
		PeakOutcome(
			trainsEntered = figure(railway.trainsEntered, "trainsEntered"),
			trainsExited = exited,
			ownInOutExits = exited - figure(railway.wrongExits, "wrongExits"),
			classABlind = loop.getWrongOutClassA() - loop.getWrongOutClassAFallback(),
			classAFallback = loop.getWrongOutClassAFallback(),
			classB = loop.getWrongOutClassB(),
			blockTransitions = figure(railway.blockTransitions, "blockTransitions"),
			failedReservations = figure(railway.failedReservations, "failedReservations"),
			endCause = checkNotNull(snapshot.endCause) { "$label: endCause missing from the run JSON" },
			stationTrackDeviations = figure(railway.stationTrackDeviations, "stationTrackDeviations"),
			stationTracks =
				checkNotNull(railway.stationTrackUses) { "$label: stationTrackUses missing from the run JSON" }
					.sortedBy { it.number }
					.map { "${it.number}:${it.plannedTrack}>${it.usedTrack}" }
		)
	return outcome to snapshot
}

/**
 * The station-track rows of a golden run: every train of [trains] in train-number order, except [notStood] (trains
 * that never stood on a station track before the run ended), on its planned track or on the track [deviations] names
 * for it.
 */
internal fun prahaStationTracks(
	trains: List<PlannedTrain>,
	deviations: Map<Int, String> = emptyMap(),
	notStood: Set<Int> = emptySet()
): List<String> =
	trains
		.filter { it.number !in notStood }
		.map { "${it.number}:${it.plannedTrack}>${deviations[it.number] ?: it.plannedTrack}" }
