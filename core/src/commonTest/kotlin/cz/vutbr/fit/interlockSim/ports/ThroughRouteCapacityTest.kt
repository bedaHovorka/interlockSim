/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.8 (Issue #1640): the capacity per through route.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import kotlin.test.Test

/** The invariants and the derived figures of [ThroughRouteCapacity], on a hand-built value. */
class ThroughRouteCapacityTest {
	private val k1 = StationTrackLength("k1", usableLengthMetres = 100.0, hasPlatform = true)
	private val k2 = StationTrackLength("k2", usableLengthMetres = 30.0, hasPlatform = true)
	private val k3 = StationTrackLength("k3", usableLengthMetres = 100.0, hasPlatform = false)

	private fun capacity(): ThroughRouteCapacity =
		ThroughRouteCapacity.of(
			trainLengthMetres = 40.0,
			stationTracks = listOf(k1, k2, k3),
			reach =
				mapOf(
					RoutePair("A", "B") to listOf("k1", "k2", "k3"),
					RoutePair("A", "C") to listOf("k3"),
					RoutePair("B", "A") to emptyList()
				)
		)

	@Test
	fun aTrackShorterThanTheTrainIsNotUsableAndATrackWithoutPlatformIsNoPassengerStop() {
		val ab = capacity().pairs.getValue(RoutePair("A", "B"))
		assertThat(ab.reachableStationTracks).containsExactly("k1", "k2", "k3")
		assertThat(ab.usableCapacity, name = "k1 and k3; k2 is 30 m for a 40 m train").isEqualTo(2)
		assertThat(ab.passengerStopCapacity, name = "k1 only; k3 has no platform").isEqualTo(1)
	}

	@Test
	fun aPairWithoutAnyLegalRouteHasCapacityZero() {
		val ba = capacity().pairs.getValue(RoutePair("B", "A"))
		assertThat(ba.usableCapacity).isEqualTo(0)
		assertThat(ba.passengerStopCapacity).isEqualTo(0)
	}

	@Test
	fun theEntryUnionCoversEveryExitInStationOrder() {
		assertThat(capacity().entryUnion("A")).containsExactly("k1", "k2", "k3")
		assertThat(capacity().entryUnion("B")).containsExactly()
	}

	@Test
	fun anUntabledPairReadsNull() {
		assertThat(capacity().pairOf("C", "A")).isNull()
		assertThat(ThroughRouteCapacity.EMPTY.pairOf("A", "B")).isNull()
	}

	@Test
	fun aReachedTrackMustBeAStationTrack() {
		assertFailure {
			ThroughRouteCapacity.of(40.0, listOf(k1), mapOf(RoutePair("A", "B") to listOf("k7")))
		}
	}
}
