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

import cz.vutbr.fit.interlockSim.sim.metrics.OverlapEpisodes
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.sim.metrics.StationTrackUse

/**
 * The railway outcome a replay must reproduce byte for byte (Issue #1482):
 *
 * - [events], the canonical event list ([RailwayEvent]);
 * - [figures], the run record's railway figures, its end cause (`classification`) and end time included, by
 *   name in a fixed order, every train named by its generation ordinal;
 * - [exits], each train's exit InOut and time;
 * - [authorCounters], the drained commands per author.
 *
 * Wall times (the run record's performance row), latencies, tokens, run id, jar and host are not part of it.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class ReplayOutcome(
	val events: List<RailwayEvent>,
	val figures: Map<String, String>,
	val exits: List<TrainExit>,
	val authorCounters: Map<String, Long>
) {
	companion object {
		/** The outcome [log] recorded, with the figures of [record] (`null` when the run delivered no run end). */
		fun of(
			log: RailwayEventLog,
			record: RunRecord?
		): ReplayOutcome = of(log.freeze(), record)

		/** The outcome of the frozen [log], with the figures of [record] (`null` when the run delivered no run end). */
		fun of(
			log: RailwayLogSnapshot,
			record: RunRecord?
		): ReplayOutcome =
			ReplayOutcome(
				events = log.events,
				figures = record?.let { figuresOf(it, log::ordinalName) } ?: mapOf(NO_RUN_RECORD to "true"),
				exits = log.exits(),
				authorCounters = log.authorCounters
			)

		/** The figure name of a run that delivered no run record. */
		const val NO_RUN_RECORD: String = "noRunRecord"

		/** The railway figures of [record], every train name passed through [train]; no wall time. */
		fun figuresOf(
			record: RunRecord,
			train: (String) -> String
		): Map<String, String> =
			linkedMapOf(
				"journeysCompleted" to record.journeysCompleted.toString(),
				"trainsEntered" to record.trainsEntered.toString(),
				"trainsExited" to record.trainsExited.toString(),
				"wrongExits" to record.wrongExits.toString(),
				"maxConcurrentTrains" to record.maxConcurrentTrains.toString(),
				"blockTransitions" to record.blockTransitions.toString(),
				"conflicts" to record.conflicts.toString(),
				"failedReservations" to record.failedReservations.toString(),
				"failedReservationsByKind" to record.failedReservationsByKind.entries.joinToString { "${it.key}=${it.value}" },
				"unresolvedAtRunEnd" to record.unresolvedAtRunEnd.toString(),
				"entryFailures" to record.entryFailures.toString(),
				"entryFailuresByKind" to record.entryFailuresByKind.entries.joinToString { "${it.key}=${it.value}" },
				"stall" to (
					record.stall?.let { stall ->
						"cycle=${stall.cycle.map(train)} knot=${stall.knot.map(train).sorted()} " +
							"ticks=${stall.persistedTicks} at=${stall.simTime}"
					} ?: ""
				),
				"expiredHoldingCount" to record.expiredHoldingCount.toString(),
				"expiredTailCount" to record.expiredTailCount.toString(),
				"staleReleaseCount" to record.staleReleaseCount.toString(),
				"partialReleaseCount" to record.partialReleaseCount.toString(),
				"capacityShownToDispatcher" to record.capacityShownToDispatcher.toString(),
				"topologyCapacity" to record.topologyCapacity.toString(),
				"unfinishedJourneys" to record.unfinishedJourneys.toString(),
				"refusedEntriesAtRunEnd" to refusedEntries(record, train),
				"wholeHoldingExpiryActs" to record.wholeHoldingExpiryActs.toString(),
				"tailExpiryActs" to record.tailExpiryActs.toString(),
				"requestExpiryActs" to record.requestExpiryActs.toString(),
				// Issue #1589: a recorded renewal replays byte-equal, its figures included.
				"routeRenewals" to record.routeRenewals.toString(),
				"maxRenewalsOfOneRoute" to record.maxRenewalsOfOneRoute.toString(),
				"longestRenewedRouteUnenteredSeconds" to record.longestRenewedRouteUnenteredSeconds.toString(),
				// Issue #1627: the refused-entry waits replay byte-equal too.
				"refusedEntryWaits" to record.refusedEntryWaits.toString(),
				"longestRefusedEntryWaitSeconds" to record.longestRefusedEntryWaitSeconds.toString(),
				"classification" to record.classification.name,
				"endTime" to record.endTime.toString(),
				"endTimeReached" to record.endTimeReached.toString(),
				// Issue #1590 (Copilot review round): the planned station-track facts the replay compares —
				// without them a differing planned or used track can never differ.
				"stationTrackUses" to
					canonicalFigure(
						record.stationTrackUses,
						train,
						trainId = StationTrackUse::trainId,
						value = { name, use -> "$name@${use.plannedTrack}:${use.usedTrack}" }
					),
				"stationTrackDeviations" to record.stationTrackDeviations.toString(),
				// Issue #1645: keyed by the run-local ordinal already, so written as recorded, in ordinal order.
				"entryAttemptsByTrain" to record.entryAttemptsByTrain.entries.joinToString { "${it.key}=${it.value}" },
				"capHits" to record.capHits.joinToString { "${it.train}:${it.cap.name}" },
				// Issue #1616: the R40 count, a railway figure; NOT_RECORDED when the run recorded none.
				NOT_ENFORCED_ROUTE_PAIRS to overlapFigure(record.conflictOverlaps?.notEnforcedRoutePairs),
				CROSSING_SECTION_PAIRS to overlapFigure(record.conflictOverlaps?.crossingSectionPairs)
			)

		/** The figure name of the not-enforced route pairs of the R40 count (Issue #1616). */
		const val NOT_ENFORCED_ROUTE_PAIRS: String = "conflictOverlaps.notEnforcedRoutePairs"

		/** The figure name of the crossing section pairs of the R40 count (Issue #1616). */
		const val CROSSING_SECTION_PAIRS: String = "conflictOverlaps.crossingSectionPairs"

		/** The figures of the R40 count: a recording that lacks one, or holds [NOT_RECORDED], is not compared on it. */
		val CONFLICT_OVERLAP_FIGURES: Set<String> = setOf(NOT_ENFORCED_ROUTE_PAIRS, CROSSING_SECTION_PAIRS)

		/** The value of a figure the run did not record. */
		const val NOT_RECORDED: String = "notRecorded"

		private fun overlapFigure(episodes: OverlapEpisodes?): String =
			episodes?.let {
				"episodes=${it.episodes} longest=${it.longestEpisodeSeconds} pairs=" +
					it.episodesByPair.entries.joinToString { (pair, count) -> "$pair=$count" }
			} ?: NOT_RECORDED

		/**
		 * The refuse-entry figure of [record] — every entry named through [train], in the order of their
		 * canonical train names (Issue #1482, fix round 1, Copilot thread Asm24). The record lists them by
		 * process-wide name, and that order is not canonical: `Train #10` sorts before `Train #9` but
		 * `Train #11` before `Train #12`, so the same trains of a run and its replay in another process came
		 * out in different orders. The canonical names sort by their generation number (`T2` before `T10`),
		 * then as text.
		 */
		private fun refusedEntries(
			record: RunRecord,
			train: (String) -> String
		): String =
			canonicalFigure(
				record.refusedEntriesAtRunEnd,
				train,
				trainId = { it.trainId },
				value = { name, entry -> "$name@${entry.inOutName}:${entry.kind}:${entry.since}" }
			)

		/**
		 * The entries of [entries] as one figure: each named through [train] over [trainId] — one canonical name
		 * per entry, handed to [value] and sorted by its generation number (`T2` before `T10`, then as text) —
		 * so a run and its replay in other processes compare by the same bytes whatever their process-local
		 * names. Sorting by the raw name would put `Train #10` before `Train #9` — the digit crossing this
		 * figure exists to prevent.
		 */
		private fun <T> canonicalFigure(
			entries: List<T>,
			train: (String) -> String,
			trainId: (T) -> String,
			value: (canonicalName: String, T) -> String
		): String =
			entries
				.map { entry ->
					val name = train(trainId(entry))
					name to value(name, entry)
				}.sortedWith(compareBy({ ordinalOf(it.first) }, { it.first }, { it.second }))
				.joinToString { it.second }

		/** The generation number of the canonical train name [name] (`T<n>`), or [Int.MAX_VALUE] for another name. */
		private fun ordinalOf(name: String): Int =
			name.takeIf { it.startsWith(RailwayEventLog.TRAIN_PREFIX) }?.drop(1)?.toIntOrNull() ?: Int.MAX_VALUE
	}
}

/**
 * The first place two railway outcomes differ (Issue #1482): the part ([section]), the index in it, the field and
 * the two values.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class ReplayDifference(
	val section: String,
	val index: Int,
	val field: String,
	val recorded: String,
	val replayed: String
) {
	/** The difference as one English sentence. */
	fun describe(): String =
		"First difference in $section at index $index, field $field: recorded $recorded, replayed $replayed"
}

/**
 * Compares a recorded and a replayed [ReplayOutcome] (Issue #1482): events by index and field, then the exits,
 * the figures and the author counters. `simTime` is compared exactly.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
object ReplayComparator {
	/** The section name of [ReplayOutcome.events]. */
	const val EVENTS: String = "events"

	/** The section name of [ReplayOutcome.exits]. */
	const val EXITS: String = "exits"

	/** The section name of [ReplayOutcome.figures]. */
	const val FIGURES: String = "figures"

	/** The section name of [ReplayOutcome.authorCounters]. */
	const val AUTHORS: String = "authorCounters"

	/** The field name of a list that is longer on one side. */
	const val MISSING: String = "presence"

	/** The first difference between [recorded] and [replayed], or `null` when they are equal. */
	fun firstDifference(
		recorded: ReplayOutcome,
		replayed: ReplayOutcome
	): ReplayDifference? =
		listDifference(EVENTS, recorded.events, replayed.events, ::eventFields)
			?: listDifference(EXITS, recorded.exits, replayed.exits, ::exitFields)
			?: mapDifference(FIGURES, recorded.figures.withUnrecordedOf(replayed.figures), replayed.figures)
			?: mapDifference(AUTHORS, recorded.authorCounters, replayed.authorCounters)

	/**
	 * Issue #1616: a recording that did not record the R40 count (an older schema, or a run wired without it)
	 * compares as not recorded: such a figure takes the replayed value, so it is never a difference.
	 */
	private fun Map<String, String>.withUnrecordedOf(replayed: Map<String, String>): Map<String, String> {
		val unrecorded =
			ReplayOutcome.CONFLICT_OVERLAP_FIGURES.filter { this[it] == null || this[it] == ReplayOutcome.NOT_RECORDED }
		return if (unrecorded.isEmpty()) this else this + unrecorded.mapNotNull { key -> replayed[key]?.let { key to it } }
	}

	private fun eventFields(event: RailwayEvent): List<Pair<String, String>> =
		listOf(
			"simTime" to event.simTime.toString(),
			"kind" to event.kind.name,
			"train" to event.train,
			"element" to event.element,
			"result" to event.result
		)

	private fun exitFields(exit: TrainExit): List<Pair<String, String>> =
		listOf("train" to exit.train, "inOut" to exit.inOut, "simTime" to exit.simTime.toString())

	private fun <T> listDifference(
		section: String,
		recorded: List<T>,
		replayed: List<T>,
		fields: (T) -> List<Pair<String, String>>
	): ReplayDifference? {
		for (index in 0 until maxOf(recorded.size, replayed.size)) {
			val left = recorded.getOrNull(index)
			val right = replayed.getOrNull(index)
			if (left == null || right == null) {
				return ReplayDifference(section, index, MISSING, describe(left, fields), describe(right, fields))
			}
			val difference =
				fields(left).zip(fields(right)).firstOrNull { (a, b) -> a.second != b.second }
			if (difference != null) {
				return ReplayDifference(section, index, difference.first.first, difference.first.second, difference.second.second)
			}
		}
		return null
	}

	private fun <T> describe(
		item: T?,
		fields: (T) -> List<Pair<String, String>>
	): String = item?.let { fields(it).joinToString(prefix = "(", postfix = ")") { (_, value) -> value } } ?: "nothing"

	private fun <V> mapDifference(
		section: String,
		recorded: Map<String, V>,
		replayed: Map<String, V>
	): ReplayDifference? {
		val keys = (recorded.keys + replayed.keys).toList()
		keys.forEachIndexed { index, key ->
			val left = recorded[key]
			val right = replayed[key]
			if (left != right) return ReplayDifference(section, index, key, left.toString(), right.toString())
		}
		return null
	}
}
