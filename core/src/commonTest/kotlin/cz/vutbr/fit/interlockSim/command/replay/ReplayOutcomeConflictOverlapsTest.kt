/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.sim.metrics.ConflictOverlapFigures
import cz.vutbr.fit.interlockSim.sim.metrics.OverlapEpisodes
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import kotlin.test.Test

/**
 * The R40 count is a railway figure (Issue #1616, kotlin-tech-lead ruling 2026-12-12): it is in
 * [ReplayOutcome.figures], so [ReplayComparator] compares it; a recording without it compares as not recorded.
 */
class ReplayOutcomeConflictOverlapsTest {
	private fun record(overlaps: ConflictOverlapFigures?): RunRecord =
		RunRecord(
			journeysCompleted = 0,
			trainsEntered = 0,
			trainsExited = 0,
			wrongExits = 0,
			maxConcurrentTrains = 0,
			blockTransitions = 0,
			conflicts = 0,
			failedReservations = 0,
			failedReservationsByKind = emptyMap(),
			unresolvedAtRunEnd = 0,
			entryFailures = 0,
			entryFailuresByKind = emptyMap(),
			stall = null,
			expiredHoldingCount = 0,
			expiredTailCount = 0,
			staleReleaseCount = 0,
			partialReleaseCount = 0,
			capacityShownToDispatcher = null,
			topologyCapacity = null,
			unfinishedJourneys = 0,
			endTime = 60.0,
			endTimeReached = true,
			classification = RunEndClassification.CUTOFF_WITH_UNFINISHED_JOURNEYS,
			conflictOverlaps = overlaps
		)

	private val log = RailwayLogSnapshot(events = emptyList(), trains = emptyList(), authorCounters = emptyMap())

	private val oneEpisode =
		ConflictOverlapFigures(OverlapEpisodes(1, 0.5, mapOf("A→B[]|C→D[]" to 1)), OverlapEpisodes.NONE)

	private fun outcome(overlaps: ConflictOverlapFigures?): ReplayOutcome = ReplayOutcome.of(log, record(overlaps))

	@Test
	fun aDifferentCountIsAReplayDifference() {
		val difference = ReplayComparator.firstDifference(outcome(oneEpisode), outcome(ConflictOverlapFigures.NONE))

		assertThat(difference?.field, name = "first differing figure").isEqualTo(ReplayOutcome.NOT_ENFORCED_ROUTE_PAIRS)
	}

	@Test
	fun anEqualCountIsNoDifference() {
		assertThat(ReplayComparator.firstDifference(outcome(oneEpisode), outcome(oneEpisode)), name = "difference").isNull()
	}

	@Test
	fun aRecordingWithoutTheCountComparesAsNotRecorded() {
		val older = outcome(oneEpisode).let { it.copy(figures = it.figures - ReplayOutcome.CONFLICT_OVERLAP_FIGURES) }

		assertThat(ReplayComparator.firstDifference(older, outcome(oneEpisode)), name = "difference").isNull()
	}

	@Test
	fun aRunThatRecordedNoCountComparesAsNotRecorded() {
		assertThat(outcome(null).figures[ReplayOutcome.NOT_ENFORCED_ROUTE_PAIRS], name = "figure")
			.isEqualTo(ReplayOutcome.NOT_RECORDED)
		assertThat(ReplayComparator.firstDifference(outcome(null), outcome(oneEpisode)), name = "difference").isNull()
	}

	@Test
	fun theFigureNamesThePairs() {
		assertThat(outcome(oneEpisode).figures[ReplayOutcome.NOT_ENFORCED_ROUTE_PAIRS], name = "figure")
			.isNotNull()
			.isEqualTo("episodes=1 longest=0.5 pairs=A→B[]|C→D[]=1")
	}
}
