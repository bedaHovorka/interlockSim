/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The run notices of the Warnings tab (Issue #1622, Goal 9B SP10.7): one WARNING entry for each counted automatic
 * that acted (rows C1-C6, during the run) and for each R9 latency breach (at run end), naming the train, the author
 * and the simulated time.
 *
 * Bounded (qa-engineer and kotlin-tech-lead ruling, 2026-12-12): at most [LIST_BOUND] entries per kind, then, at run
 * end, one summary entry per kind with the count, so the Warnings list stays bounded on the EDT. An automatic's
 * summary takes its total from the run snapshot's `countedAutomatics`, never below the acts seen.
 *
 * Pure bookkeeping, no Swing; **EDT-only** like the Warnings tab it feeds, except [breachNotices], which keeps no
 * state and runs on any thread.
 *
 * @since Issue #1622 (Goal 9B SP10.7)
 */
internal class RunNoticeLog {
	/** The acts seen this run, per row. */
	private val seen = mutableMapOf<CountedAutomatic, Long>()

	/** The acts seen this run, per row (a copy). */
	val observed: Map<CountedAutomatic, Long> get() = seen.toMap()

	/** Forget the previous run's acts. */
	fun reset() {
		seen.clear()
	}

	/**
	 * One counted act of [row] on [trainId] at [simTime]: the entry to list, or `null` once the row has listed
	 * [LIST_BOUND] entries.
	 */
	fun act(
		row: CountedAutomatic,
		trainId: String,
		simTime: Double
	): CollisionWarning.RunNotice? {
		val count = (seen[row] ?: 0L) + 1L
		seen[row] = count
		if (count > LIST_BOUND) return null
		return CollisionWarning.RunNotice(
			trainId = trainId,
			author = row.author.name,
			kind = row.name,
			text = "${label(row)} by ${row.author.name}: train $trainId",
			time = simTime
		)
	}

	/**
	 * The run-end entries: [breaches], the R9 entries of [snapshot]'s command stream ([breachNotices], built off the
	 * EDT where the caller can), and one summary for each automatic row past the bound. [runEndTime] stamps the
	 * summaries.
	 */
	fun runEnd(
		snapshot: DispatcherRunSnapshot?,
		runEndTime: Double,
		breaches: List<CollisionWarning.RunNotice> = breachNotices(snapshot, runEndTime)
	): List<CollisionWarning.RunNotice> = breaches + automaticSummaries(snapshot, runEndTime)

	private fun automaticSummaries(
		snapshot: DispatcherRunSnapshot?,
		runEndTime: Double
	): List<CollisionWarning.RunNotice> =
		LABELS.keys.mapNotNull { row ->
			val observed = seen[row] ?: 0L
			val recorded = snapshot?.countedAutomatics?.get(row.name)
			if (recorded != null && recorded != observed) {
				logger.warn { "The Warnings tab saw $observed acts of $row; the run record counts $recorded" }
			}
			// The acts seen are a lower bound: a manual stop whose run-end hand-off timed out freezes no expiry count.
			val total = maxOf(recorded ?: 0L, observed)
			if (total > LIST_BOUND) summary(row.name, label(row), total, minOf(observed, LIST_BOUND), runEndTime) else null
		}

	private fun label(row: CountedAutomatic): String = LABELS.getValue(row)

	/** The bound and the labels. @since Issue #1622 (Goal 9B SP10.7) */
	companion object {
		private val logger = KotlinLogging.logger {}

		/** At most this many entries per kind; the rest are counted in a summary entry. */
		const val LIST_BOUND: Long = 20L

		/** The kind of an R9 latency-breach entry. */
		const val R9_KIND = "R9_LATENCY_BREACH"

		/**
		 * The R9 entries of [snapshot]'s command stream: one per latency breach, at most [LIST_BOUND], then one summary
		 * stamped [runEndTime]; none without a routing thread. Pure and thread-safe: it converts the whole command
		 * stream, so a caller builds it before the hand-off to the EDT (at most [LIST_BOUND] + 1 immutable entries).
		 */
		fun breachNotices(
			snapshot: DispatcherRunSnapshot?,
			runEndTime: Double
		): List<CollisionWarning.RunNotice> {
			val recording = recordingOf(snapshot) ?: return emptyList()
			val breaches = recording.commands.filter { it.isEmergencyLatencyBreach }
			val listed =
				breaches.take(LIST_BOUND.toInt()).map { breach ->
					val author = breach.author?.name
					CollisionWarning.RunNotice(
						trainId = breach.trainName,
						author = author,
						kind = R9_KIND,
						text =
							"R9 latency breach by ${author ?: NONE}: train ${breach.trainName ?: NONE}, " +
								"tick ${breach.drainTick} (snapshot ${breach.snapshotTick}, lag ${breach.drainLagFromSnapshot})",
						time = recording.drainSimTime(breach)
					)
				}
			val total = breaches.size.toLong()
			val tail = if (total > LIST_BOUND) listOf(summary(R9_KIND, R9_LABEL, total, LIST_BOUND, runEndTime)) else emptyList()
			return listed + tail
		}

		/** The recording of [snapshot]'s command stream, or `null` for none or one that does not convert (logged). */
		private fun recordingOf(snapshot: DispatcherRunSnapshot?): CommandStreamRecording? {
			val stream = snapshot?.commandStream ?: return null
			return try {
				stream.toRecording()
			} catch (e: IllegalArgumentException) {
				logger.warn(e) { "The run's command stream does not convert; the Warnings tab lists no R9 breach" }
				null
			}
		}

		private fun summary(
			kind: String,
			label: String,
			total: Long,
			listed: Long,
			runEndTime: Double
		) = CollisionWarning.RunNotice(
			trainId = null,
			author = null,
			kind = kind,
			text = "$label: $total acts, $listed listed",
			time = runEndTime
		)

		private const val R9_LABEL = "R9 latency breach"
		private const val NONE = "–"

		/** The automatic rows listed, with their labels (qa-engineer wording, ruling F4). */
		private val LABELS: Map<CountedAutomatic, String> =
			linkedMapOf(
				CountedAutomatic.EXPIRY_WHOLE_HOLDING to "Expiry (whole holding)",
				CountedAutomatic.EXPIRY_OCCUPYING_TAIL to "Expiry (stalled tail)",
				CountedAutomatic.EXPIRY_ON_REQUEST to "Expiry (on another train's request)",
				CountedAutomatic.SWEEP_STALE to "Sweep (stale)",
				CountedAutomatic.SWEEP_PARTIAL to "Sweep (partial)",
				CountedAutomatic.SWEEP_PHANTOM to "Sweep (phantom)"
			)
	}
}
