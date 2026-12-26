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
import cz.vutbr.fit.interlockSim.sim.RetryCap
import cz.vutbr.fit.interlockSim.sim.metrics.CapHit
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.sim.metrics.StationTrackUse
import kotlin.test.Test

/**
 * The run record lists the refused entries by process-wide train name, so the same two trains come out as T2, T1 in
 * a process whose trains are `Train #9` and `Train #10`, and as T1, T2 in one whose trains are `Train #11` and
 * `Train #12`. The figure sorts them by their canonical names, so two equivalent runs give the same bytes.
 */
class ReplayOutcomeCanonicalOrderTest {
	private fun record(
		refused: List<RefusedEntry> = emptyList(),
		stationTrackUses: List<StationTrackUse> = emptyList(),
		entryAttemptsByTrain: Map<String, Int> = emptyMap(),
		capHits: List<CapHit> = emptyList()
	): RunRecord =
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
			refusedEntriesAtRunEnd = refused.sortedBy { it.trainId },
			stationTrackUses = stationTrackUses,
			entryAttemptsByTrain = entryAttemptsByTrain,
			capHits = capHits
		)

	/** The snapshot whose trains carry the canonical names of [trainNames], in that order. */
	private fun log(vararg trainNames: String): RailwayLogSnapshot =
		RailwayLogSnapshot(events = emptyList(), trains = trainNames.toList(), authorCounters = emptyMap())

	/** The figure of a run whose two refused trains were generated first and second under [first] and [second]. */
	private fun refusedFigure(
		first: String,
		second: String
	): String? {
		val refused =
			listOf(
				RefusedEntry(first, "west", EntryRefusalKind.NON_CONTIGUOUS, since = 10.0),
				RefusedEntry(second, "east", EntryRefusalKind.NON_CONTIGUOUS, since = 12.0)
			)
		return ReplayOutcome.of(log(first, second), record(refused)).figures["refusedEntriesAtRunEnd"]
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
		val refused = trains.map { RefusedEntry(it, "west", EntryRefusalKind.NON_CONTIGUOUS, since = 1.0) }

		val figure = ReplayOutcome.of(log(*trains.toTypedArray()), record(refused)).figures["refusedEntriesAtRunEnd"]

		assertThat(figure).isEqualTo((1..10).joinToString { "T$it@west:NON_CONTIGUOUS:1.0" })
	}

	// ── the station-track figures (Issue #1590, Copilot round) ──────────────

	/**
	 * Issue #1590 (Copilot review round): `stationTrackUses` and `stationTrackDeviations` belong to the figures
	 * the replay compares — without them a differing planned station track can never differ. The uses sort by
	 * the canonical train name, so two equivalent runs give the same bytes however their process-local names
	 * cross a digit boundary (the same rule the refused entries follow).
	 */
	@Test
	fun `equivalent runs whose train names cross a digit boundary give the same station-track figures`() {
		val uses =
			listOf(
				StationTrackUse(9, "Train #9", "p2", "p3"),
				StationTrackUse(10, "Train #10", "p4", "p4")
			)

		val figures = ReplayOutcome.of(log("Train #9", "Train #10"), record(stationTrackUses = uses)).figures

		assertThat(figures["stationTrackUses"]).isEqualTo("T1@p2:p3, T2@p4:p4")
		assertThat(figures["stationTrackDeviations"]).isEqualTo("1")
	}

	@Test
	fun `the station-track uses figure sorts by generation number and not as text`() {
		val trains = (1..10).map { "Train #${100 + it}" }
		val uses = trains.mapIndexed { index, name -> StationTrackUse(index + 1, name, "p1", "p2") }

		val figure =
			ReplayOutcome.of(log(*trains.toTypedArray()), record(stationTrackUses = uses)).figures["stationTrackUses"]

		assertThat(figure).isEqualTo((1..10).joinToString { "T$it@p1:p2" })
	}

	/** The record of train #1 planned on `p2` and standing on [usedTrack] (Issue #1590). */
	private fun standsWithUsed(usedTrack: String): RunRecord =
		record(stationTrackUses = listOf(StationTrackUse(1, "Train #1", "p2", usedTrack)))

	/** Replay can tell two equivalent-looking runs apart by a differing planned station track (Issue #1590). */
	@Test
	fun `a differing station track in the replayed record shows as a figures difference`() {
		val recorded = ReplayOutcome.of(log("Train #1"), standsWithUsed("p3"))

		val replayed = ReplayOutcome.of(log("Train #1"), standsWithUsed("p4"))

		val difference = ReplayComparator.firstDifference(recorded, replayed)

		assertThat(difference?.field).isEqualTo("stationTrackUses")
		assertThat(difference?.section).isEqualTo(ReplayComparator.FIGURES)
	}

	// ── the entry attempts and cap hits (Issue #1645) ──────────────

	/**
	 * Issue #1645: the entry attempts per train and the cap hits are replay-compared figures. Both are keyed by the
	 * run-local ordinal already, so they are written as recorded, in ordinal order.
	 */
	@Test
	fun `the entry attempts and the cap hits are compared figures`() {
		val record =
			record(
				entryAttemptsByTrain = linkedMapOf("T1" to 1, "T2" to 2, "T10" to 1),
				capHits = listOf(CapHit("T2", RetryCap.MAX_ENTRY_ATTEMPTS))
			)

		val figures = ReplayOutcome.of(log("Train #9", "Train #10"), record).figures

		assertThat(figures["entryAttemptsByTrain"]).isEqualTo("T1=1, T2=2, T10=1")
		assertThat(figures["capHits"]).isEqualTo("T2:MAX_ENTRY_ATTEMPTS")
	}
}
