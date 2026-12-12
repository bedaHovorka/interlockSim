/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482, fix round 1, Copilot thread Asm24): the refused entries of the replay figures are in canonical order.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.sim.EntryRefusalKind
import cz.vutbr.fit.interlockSim.sim.RefusedEntry
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import kotlin.test.Test

/**
 * The run record lists the refused entries by process-wide train name, so the same two trains come out as T2, T1 in
 * a process whose trains are `Train #9` and `Train #10`, and as T1, T2 in one whose trains are `Train #11` and
 * `Train #12`. The figure sorts them by their canonical names, so two equivalent runs give the same bytes.
 */
class ReplayOutcomeCanonicalOrderTest {
	private fun record(refused: List<RefusedEntry>): RunRecord =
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
			refusedEntriesAtRunEnd = refused.sortedBy { it.trainId }
		)

	/** The figure of a run whose two refused trains were generated first and second under [first] and [second]. */
	private fun refusedFigure(
		first: String,
		second: String
	): String? {
		val log = RailwayLogSnapshot(events = emptyList(), trains = listOf(first, second), authorCounters = emptyMap())
		val refused =
			listOf(
				RefusedEntry(first, "west", EntryRefusalKind.NON_CONTIGUOUS, since = 10.0),
				RefusedEntry(second, "east", EntryRefusalKind.NON_CONTIGUOUS, since = 12.0)
			)
		return ReplayOutcome.of(log, record(refused)).figures["refusedEntriesAtRunEnd"]
	}

	@Test
	fun `equivalent runs whose train names cross a digit boundary give the same refused entries figure`() {
		val crossing = refusedFigure("Train #9", "Train #10")
		val notCrossing = refusedFigure("Train #11", "Train #12")

		assertThat(crossing).isEqualTo(notCrossing)
		assertThat(crossing).isEqualTo("T1@west:NON_CONTIGUOUS:10.0, T2@east:NON_CONTIGUOUS:12.0")
	}

	@Test
	fun `canonical names sort by generation number and not as text`() {
		val trains = (1..10).map { "Train #${100 + it}" }
		val log = RailwayLogSnapshot(events = emptyList(), trains = trains, authorCounters = emptyMap())
		val refused = trains.map { RefusedEntry(it, "west", EntryRefusalKind.NON_CONTIGUOUS, since = 1.0) }

		val figure = ReplayOutcome.of(log, record(refused)).figures["refusedEntriesAtRunEnd"]

		assertThat(figure).isEqualTo((1..10).joinToString { "T$it@west:NON_CONTIGUOUS:1.0" })
	}
}
