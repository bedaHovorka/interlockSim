/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.8 (Issue #1640): the capacity per through route of the shipped stations.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.StationTrackLength
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.sim.SwitchLegalPairs
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * [throughRouteCapacityOf] on the three shipped `ShuntingLoop` stations (Issue #1640). Every expected figure is a
 * hand-written literal: Praha from the table "Switch legality and the changes it forced" of
 * `docs/PRAHA_PEAK_TIMETABLE.md` section 4, vyhybna and Červený Újezd from the railway-civil-engineer's hand-checked
 * table of the PR. Every pair not listed has no switch-legal route and must read an empty reach.
 */
class ThroughRouteCapacityOfTest : CommonKoinTestBase() {
	private companion object {
		const val TRAIN_LENGTH: Double = 40.0
		const val TRACK_LENGTH: Double = 100.0

		/** Praha, section 4 of `PRAHA_PEAK_TIMETABLE.md`, one row per north/south group, both directions. */
		val PRAHA_GROUPS: List<Triple<List<String>, List<String>, List<String>>> =
			listOf(
				Triple(listOf("N-Lib-1"), listOf("S-Vin-1", "S-Vin-2"), listOf("k1", "k2")),
				Triple(listOf("N-Lib-2"), listOf("S-Vin-1", "S-Vin-2"), listOf("k3", "k4")),
				Triple(listOf("N-Lib-2"), listOf("S-Vrs-1", "S-Vrs-2", "S-Vrs-3"), listOf("k4")),
				Triple(listOf("N-Vys-1"), listOf("S-Vrs-1", "S-Vrs-2", "S-Vrs-3"), listOf("k5", "k6")),
				Triple(listOf("N-Vys-2"), listOf("S-Vrs-1", "S-Vrs-2", "S-Vrs-3"), listOf("k7", "k8")),
				Triple(listOf("N-Vys-2"), listOf("S-Bypass"), listOf("k8", "k9")),
				Triple(listOf("N-Bypass"), listOf("S-Bypass"), listOf("k9"))
			)

		/** vyhybna: both station tracks lie on the one route each way (railway-civil-engineer table). */
		val VYHYBNA_REACH: Map<RoutePair, List<String>> =
			mapOf(
				RoutePair("A", "B") to listOf("k1", "k2"),
				RoutePair("B", "A") to listOf("k1", "k2")
			)

		/** The four station tracks of Červený Újezd (rows 30-33, signals `w30`-`w33` / `e30`-`e33`). */
		val CU_ALL: List<String> = listOf("k1", "k2", "k3", "k4")

		/**
		 * Červený Újezd (railway-civil-engineer table; `1B-SP3 D4`): both throats are full ladders (`vW1`-`vW6`,
		 * `vE1`-`vE6`), so each of the two west InOuts reaches each of the four station tracks towards each of the two
		 * east InOuts, and back. A same-side pair has no route.
		 */
		val CERVENY_UJEZD_REACH: Map<RoutePair, List<String>> =
			listOf("west_entry_1", "west_entry_2")
				.flatMap { west ->
					listOf("east_exit_1", "east_exit_2").flatMap { east ->
						listOf(RoutePair(west, east) to CU_ALL, RoutePair(east, west) to CU_ALL)
					}
				}.toMap()

		/** Červený Újezd, the per-entry union over the exits: every station track from every InOut. */
		val CERVENY_UJEZD_ENTRY_UNION: Map<String, List<String>> =
			listOf("west_entry_1", "west_entry_2", "east_exit_1", "east_exit_2").associateWith { CU_ALL }
	}

	private fun context(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

	private fun pragueExpected(): Map<RoutePair, List<String>> =
		PRAHA_GROUPS
			.flatMap { (norths, souths, tracks) ->
				norths.flatMap { north ->
					souths.flatMap { south -> listOf(RoutePair(north, south) to tracks, RoutePair(south, north) to tracks) }
				}
			}.toMap()

	/** Every ordered InOut pair of [capacity] with a non-empty reach, as the reach. */
	private fun reachOf(capacity: ThroughRouteCapacity): Map<RoutePair, List<String>> =
		capacity.pairs
			.filterValues { it.reachableStationTracks.isNotEmpty() }
			.mapValues { it.value.reachableStationTracks }

	@Test
	fun prahaReachEqualsTheSwitchLegalityTableOfTheTimetableDocumentRowByRow() {
		val ctx = context(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML)
		val capacity = throughRouteCapacityOf(ctx, TRAIN_LENGTH, setOf("k9"))

		assertThat(reachOf(capacity), name = "Praha reach per through route").isEqualTo(pragueExpected())
		assertThat(capacity.pairs.size, name = "every ordered InOut pair (11 InOuts)").isEqualTo(11 * 10)
		assertThat(capacity.pairs.count { it.value.reachableStationTracks.isNotEmpty() }, name = "legal pairs")
			.isEqualTo(15 + 15)
	}

	@Test
	fun prahaPinsTheR49CaseFromNLib2() {
		val capacity =
			throughRouteCapacityOf(context(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML), TRAIN_LENGTH, setOf("k9"))

		assertThat(capacity.pairOf("N-Lib-2", "S-Vin-1")!!.reachableStationTracks).containsExactly("k3", "k4")
		assertThat(capacity.pairOf("N-Lib-2", "S-Vrs-3")!!.usableCapacity, name = "R49 train #10").isEqualTo(1)
		assertThat(capacity.entryUnion("N-Lib-2"), name = "the per-entry union is the derived figure")
			.containsExactly("k3", "k4")
	}

	@Test
	fun prahaK9IsUsableButNoPassengerStop() {
		val capacity =
			throughRouteCapacityOf(context(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML), TRAIN_LENGTH, setOf("k9"))

		val bypass = capacity.pairOf("N-Bypass", "S-Bypass")!!
		assertThat(bypass.usableCapacity).isEqualTo(1)
		assertThat(bypass.passengerStopCapacity).isEqualTo(0)
		val vysBypass = capacity.pairOf("N-Vys-2", "S-Bypass")!!
		assertThat(vysBypass.usableCapacity).isEqualTo(2)
		assertThat(vysBypass.passengerStopCapacity).isEqualTo(1)
		assertThat(capacity.stationTracks.map { it.name }, name = "station tracks in Station order")
			.containsExactly("k1", "k2", "k3", "k4", "k5", "k6", "k7", "k8", "k9")
		assertThat(capacity.stationTracks.all { it.usableLengthMetres == TRACK_LENGTH }).isTrue()
	}

	@Test
	fun vyhybnaReachIsTheHandCheckedTable() {
		val capacity = throughRouteCapacityOf(context(NetworkResources.VYHYBNA_XML), TRAIN_LENGTH, emptySet())

		assertThat(reachOf(capacity)).isEqualTo(VYHYBNA_REACH)
		assertThat(capacity.pairOf("A", "B")!!.passengerStopCapacity).isEqualTo(2)
	}

	@Test
	fun cervenyUjezdReachIsTheHandCheckedTableAndTheTopologyCapacityIsFour() {
		val ctx = context(NetworkResources.CERVENY_UJEZD_XML)
		val capacity = throughRouteCapacityOf(ctx, TRAIN_LENGTH, emptySet())

		assertThat(Station.from(ctx).topologyCapacity).isEqualTo(4)
		assertThat(reachOf(capacity)).isEqualTo(CERVENY_UJEZD_REACH)
		for ((entry, union) in CERVENY_UJEZD_ENTRY_UNION) {
			assertThat(capacity.entryUnion(entry), name = "union from $entry").isEqualTo(union)
		}
	}

	@Test
	fun theUsableLengthsAreTheStationLengths() {
		for (xml in listOf(
			NetworkResources.VYHYBNA_XML,
			NetworkResources.CERVENY_UJEZD_XML,
			NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML
		)) {
			val ctx = context(xml)
			val station = Station.from(ctx).platformTracks.map { it.name to it.usableLengthMetres }
			val capacity = throughRouteCapacityOf(ctx, TRAIN_LENGTH, emptySet())
			assertThat(capacity.stationTracks.map { it.name to it.usableLengthMetres }).isEqualTo(station)
		}
	}

	@Test
	fun aStationTrackShorterThanTheTrainIsNotUsable() {
		val shortK1 =
			NetworkResources.VYHYBNA_XML.replace(
				"""fromX="16" fromY="8" toX="25" toY="8" fromSegment="F" toSegment="A" length="100.0"""",
				"""fromX="16" fromY="8" toX="25" toY="8" fromSegment="F" toSegment="A" length="30.0""""
			)
		check(shortK1 != NetworkResources.VYHYBNA_XML) { "the vyhybna fixture changed; the short-track edit missed" }
		val capacity = throughRouteCapacityOf(context(shortK1), TRAIN_LENGTH, emptySet())

		assertThat(capacity.stationTracks.first { it.name == "k1" })
			.isEqualTo(StationTrackLength("k1", usableLengthMetres = 30.0, hasPlatform = true))
		val ab = capacity.pairOf("A", "B")!!
		assertThat(ab.reachableStationTracks, name = "reach is topology only").containsExactly("k1", "k2")
		assertThat(ab.usableCapacity, name = "k1 is 30 m for a 40 m train").isEqualTo(1)
		assertThat(ab.passengerStopCapacity).isEqualTo(1)
	}

	@Test
	fun theReachEqualsTheStationTracksOfTheRouteTableThroughRoutes() {
		for (xml in listOf(
			NetworkResources.VYHYBNA_XML,
			NetworkResources.CERVENY_UJEZD_XML,
			NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML
		)) {
			val ctx = context(xml)
			val capacity = throughRouteCapacityOf(ctx, TRAIN_LENGTH, emptySet())
			val table = buildRouteTable(context(xml))
			assertThat(capacity.pairs.keys, name = "the same ordered InOut pairs").isEqualTo(table.throughRoutes.keys)
			for ((pair, lookup) in table.throughRoutes) {
				val fromTable =
					when (lookup) {
						is RouteLookup.Found -> lookup.routes.mapNotNull { it.stationTrackName }.toSet()
						RouteLookup.NoRoute -> emptySet()
						is RouteLookup.BudgetExceeded -> error("$pair is over the route table budget: report to the TSE")
					}
				assertThat(capacity.pairOf(pair.fromName, pair.toName)!!.reachableStationTracks.toSet(), name = "$pair")
					.isEqualTo(fromTable)
			}
		}
	}

	@Test
	fun everyLegalRouteOfTheShippedStationsCrossesExactlyOneStationTrack() {
		for (xml in listOf(
			NetworkResources.VYHYBNA_XML,
			NetworkResources.CERVENY_UJEZD_XML,
			NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML
		)) {
			val ctx = context(xml)
			val tracks = Station.from(ctx).platformTracks.map { it.block }
			val legal = SwitchLegalPairs(ctx)
			val inOuts = ctx.getInOuts().toList()
			val crossed =
				inOuts
					.flatMap { from -> inOuts.filter { it !== from && legal.accepts(from, it) }.map { from to it } }
					.flatMap { (from, to) ->
						ctx.getRouteFinder().findRoutes(from.staticRef, to.staticRef, ctx).mapIndexed { index, route ->
							"${from.name}>${to.name}#$index" to
								tracks.count { track -> route.segments.any { it === track || it === track.staticRef } }
						}
					}.toMap()
			assertThat(crossed.filter { it.value != 1 }.keys, name = "routes crossing not exactly one station track")
				.isEqualTo(emptySet())
		}
	}
}
