/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.ports.RouteEnds
import cz.vutbr.fit.interlockSim.ports.SectionCrossing
import kotlin.test.Test

/**
 * The R40 count (Issue #1616) on hand-built states: two routes `A` (sections a1, a2, a3) and `B` (b1, b2, b3) form
 * a not-enforced pair; sections a2 and b2 cross. Every event is fed by hand, as the kernel's block events would.
 */
class ConflictOverlapCounterTest {
	private fun counter(): ConflictOverlapCounter =
		ConflictOverlapCounter(
			routeSections = mapOf(ROUTE_A to listOf("a1", "a2", "a3"), ROUTE_B to listOf("b1", "b2", "b3")),
			notEnforcedPairs = listOf(ROUTE_A to ROUTE_B),
			crossingPairs = listOf(SectionCrossing("a2", "b2"))
		)

	private fun ConflictOverlapCounter.grant(
		train: String,
		sections: List<String>,
		at: Double
	) = sections.forEach { onReserved(it, train, at) }

	private fun ConflictOverlapCounter.free(
		train: String,
		sections: List<String>,
		at: Double
	) = sections.forEach { onReleased(it, train, at) }

	/**
	 * Review finding of #1616: a route of one section has no order to check, so its direction comes from the
	 * neighbour sections the train holds. Four single-section routes: X→Y and Y→X over `s`, P→Q and Q→P over `t`,
	 * `s` crosses `t`; `x0`/`y0` touch `s` at its X/Y end, `p0`/`q0` touch `t` at its P/Q end.
	 */
	private fun singleSectionCounter(): ConflictOverlapCounter =
		ConflictOverlapCounter(
			routeSections = mapOf(X_Y to listOf("s"), Y_X to listOf("s"), P_Q to listOf("t"), Q_P to listOf("t")),
			notEnforcedPairs = listOf(P_Q to X_Y, P_Q to Y_X, Q_P to X_Y, Q_P to Y_X),
			crossingPairs = listOf(SectionCrossing("s", "t")),
			routeEnds =
				mapOf(
					X_Y to RouteEnds(listOf("x0"), listOf("y0")),
					Y_X to RouteEnds(listOf("y0"), listOf("x0")),
					P_Q to RouteEnds(listOf("p0"), listOf("q0")),
					Q_P to RouteEnds(listOf("q0"), listOf("p0"))
				)
		)

	@Test
	fun twoCrossingBidirectionalSingleSectionRoutesHeldOnceCountOneEpisode() {
		val counter = singleSectionCounter()
		// T1 stands on x0 and is granted s (X→Y); T2 stands on p0 and is granted t (P→Q).
		counter.grant("T1", listOf("x0", "s"), 0.0)
		counter.grant("T2", listOf("p0", "t"), 1.0)
		counter.free("T1", listOf("x0", "s"), 4.0)

		val figures = counter.figures(liveEpisodesAt = null).notEnforcedRoutePairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.episodesByPair, name = "pairs").isEqualTo(mapOf("$P_Q|$X_Y" to 1))
	}

	@Test
	fun aSingleSectionRouteTakesItsDirectionFromTheSectionReservedAheadOfIt() {
		val counter = singleSectionCounter()
		// Neither train holds a section behind it; each commit reserves the section ahead after the route's own.
		counter.grant("T1", listOf("s", "x0"), 0.0)
		counter.grant("T2", listOf("t", "q0"), 1.0)

		val figures = counter.figures(liveEpisodesAt = 5.0).notEnforcedRoutePairs

		assertThat(figures.episodesByPair, name = "pairs").isEqualTo(mapOf("$P_Q|$Y_X" to 1))
	}

	@Test
	fun aSingleSectionRouteHeldWithNoNeighbourIsNotCounted() {
		val counter = singleSectionCounter()
		// A train that holds only the section itself (it started on it) has no known direction.
		counter.grant("T1", listOf("s"), 0.0)
		counter.grant("T2", listOf("p0", "t"), 1.0)

		assertThat(counter.figures(liveEpisodesAt = 5.0).notEnforcedRoutePairs.episodes, name = "episodes").isEqualTo(0)
	}

	@Test
	fun aSingleSectionRouteFromTheNetworkEdgeIsLiveForATrainEnteringFromIt() {
		val counter =
			ConflictOverlapCounter(
				routeSections = mapOf(IN_Y to listOf("s"), Y_IN to listOf("s"), P_Q to listOf("t")),
				notEnforcedPairs = listOf(IN_Y to P_Q, P_Q to Y_IN),
				crossingPairs = emptyList(),
				routeEnds =
					mapOf(
						IN_Y to RouteEnds(emptyList(), listOf("y0")),
						Y_IN to RouteEnds(listOf("y0"), emptyList()),
						P_Q to RouteEnds(listOf("p0"), listOf("q0"))
					)
			)
		// T1 enters from the InOut end of s: nothing lies behind it there.
		counter.grant("T1", listOf("s"), 0.0)
		counter.grant("T2", listOf("p0", "t"), 1.0)

		assertThat(counter.figures(liveEpisodesAt = 5.0).notEnforcedRoutePairs.episodesByPair, name = "pairs")
			.isEqualTo(mapOf("$IN_Y|$P_Q" to 1))
	}

	@Test
	fun bothRoutesOfANotEnforcedPairLiveAtOnceCountOneEpisode() {
		val counter = counter()
		counter.grant("T1", listOf("a1", "a2", "a3"), 10.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 14.0)
		counter.free("T1", listOf("a1", "a2", "a3"), 20.0)

		val figures = counter.figures(liveEpisodesAt = 30.0).notEnforcedRoutePairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.longestEpisodeSeconds, name = "longest episode").isEqualTo(6.0)
		assertThat(figures.episodesByPair, name = "pairs").isEqualTo(mapOf("$ROUTE_A|$ROUTE_B" to 1))
	}

	@Test
	fun anOverlapShorterThanOneControlPeriodCountsOne() {
		val counter = counter()
		counter.grant("T1", listOf("a1", "a2", "a3"), 10.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 10.5)
		counter.free("T1", listOf("a1", "a2", "a3"), 11.0)

		val figures = counter.figures(liveEpisodesAt = null).notEnforcedRoutePairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.longestEpisodeSeconds, name = "longest episode").isEqualTo(0.5)
	}

	@Test
	fun aRouteStaysLiveUntilItsLastSectionIsReleased() {
		val counter = counter()
		counter.grant("T1", listOf("a1", "a2", "a3"), 0.0)
		// Passage frees the sections behind the train; the route is live while a3 is held.
		counter.free("T1", listOf("a1", "a2"), 5.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 6.0)
		counter.free("T1", listOf("a3"), 9.0)

		val figures = counter.figures(liveEpisodesAt = null).notEnforcedRoutePairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.longestEpisodeSeconds, name = "longest episode").isEqualTo(3.0)
	}

	@Test
	fun aRouteHeldOnlyInPartIsNotLive() {
		val counter = counter()
		counter.grant("T1", listOf("a1", "a2"), 0.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 1.0)

		assertThat(counter.figures(liveEpisodesAt = 10.0).notEnforcedRoutePairs.episodes, name = "episodes").isEqualTo(0)
	}

	@Test
	fun theSameSectionsHeldInTheOppositeDirectionAreNotTheRoute() {
		val counter = counter()
		// Reserved in reverse travel order: the reverse route over the same sections, not route A.
		counter.grant("T1", listOf("a3", "a2", "a1"), 0.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 1.0)

		assertThat(counter.figures(liveEpisodesAt = 10.0).notEnforcedRoutePairs.episodes, name = "episodes").isEqualTo(0)
	}

	@Test
	fun anEpisodeOpenAtTheRunEndIsMeasuredUpToIt() {
		val counter = counter()
		counter.grant("T1", listOf("a1", "a2", "a3"), 10.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 12.0)

		val figures = counter.figures(liveEpisodesAt = 40.0).notEnforcedRoutePairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.longestEpisodeSeconds, name = "longest episode").isEqualTo(28.0)
	}

	@Test
	fun twoSeparateOverlapsCountTwoEpisodesAndKeepTheLongest() {
		val counter = counter()
		counter.grant("T1", listOf("a1", "a2", "a3"), 0.0)
		counter.grant("T2", listOf("b1", "b2", "b3"), 1.0)
		counter.free("T2", listOf("b1", "b2", "b3"), 2.0)
		counter.grant("T3", listOf("b1", "b2", "b3"), 3.0)
		counter.free("T1", listOf("a1", "a2", "a3"), 7.0)

		val figures = counter.figures(liveEpisodesAt = null).notEnforcedRoutePairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(2)
		assertThat(figures.longestEpisodeSeconds, name = "longest episode").isEqualTo(4.0)
		assertThat(figures.episodesByPair, name = "pairs").isEqualTo(mapOf("$ROUTE_A|$ROUTE_B" to 2))
	}

	@Test
	fun bothSectionsOfACrossingPairOccupiedAtOnceCountOneEpisode() {
		val counter = counter()
		counter.onOccupied("a2", 3.0)
		counter.onOccupied("b2", 4.0)
		counter.onCleared("b2", 4.25)
		counter.onCleared("a2", 5.0)

		val figures = counter.figures(liveEpisodesAt = null).crossingSectionPairs

		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.longestEpisodeSeconds, name = "longest episode").isEqualTo(0.25)
		assertThat(figures.episodesByPair, name = "pairs").isEqualTo(mapOf("a2|b2" to 1))
	}

	@Test
	fun oneOccupiedSectionOfACrossingPairIsNoEpisode() {
		val counter = counter()
		counter.onOccupied("a2", 3.0)
		counter.onCleared("a2", 5.0)
		counter.onOccupied("b2", 6.0)

		assertThat(counter.figures(liveEpisodesAt = 10.0).crossingSectionPairs.episodes, name = "episodes").isEqualTo(0)
	}

	@Test
	fun aNetworkWithNoPairWritesZeroAndAnEmptyPairList() {
		val counter = ConflictOverlapCounter(emptyMap(), emptyList(), emptyList())
		counter.onReserved("x", "T1", 0.0)
		counter.onOccupied("x", 1.0)

		assertThat(counter.figures(liveEpisodesAt = 5.0), name = "figures").isEqualTo(ConflictOverlapFigures.NONE)
	}

	private companion object {
		const val ROUTE_A = "S1→S2[]"
		const val ROUTE_B = "S3→S4[]"
		const val X_Y = "X→Y[]"
		const val Y_X = "Y→X[]"
		const val P_Q = "P→Q[]"
		const val Q_P = "Q→P[]"
		const val IN_Y = "IN→Y[]"
		const val Y_IN = "Y→IN[]"
	}
}
