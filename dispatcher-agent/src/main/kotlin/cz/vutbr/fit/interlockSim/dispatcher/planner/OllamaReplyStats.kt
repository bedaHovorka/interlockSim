/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyFacts
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Nearest-rank p50, p95 and maximum of one per-reply figure ([nearestRankPercentile]).
 *
 * @property p50 The median.
 * @property p95 The 95th percentile.
 * @property max The maximum.
 */
@Serializable
data class ReplyFigureDistribution(
	val p50: Long,
	val p95: Long,
	val max: Long
) {
	companion object {
		/** The distribution of [samples]; `null` when there is none (absent is not zero). */
		fun of(samples: List<Long>): ReplyFigureDistribution? {
			val p50 = nearestRankPercentile(samples, P50) ?: return null
			return ReplyFigureDistribution(
				p50,
				checkNotNull(nearestRankPercentile(samples, P95)),
				checkNotNull(nearestRankPercentile(samples, MAX))
			)
		}

		private const val P50 = 50.0
		private const val P95 = 95.0
		private const val MAX = 100.0
	}
}

/**
 * The `/api/chat` replies of the silent cycles of one cause, summed (Issue #1635).
 *
 * @property replies How many replies those cycles made.
 * @property evalCount The sum of their `eval_count` (a reply without one adds nothing).
 * @property thinkingChars The sum of their `thinking` lengths.
 * @property contentChars The sum of their `content` lengths.
 */
@Serializable
data class ReplyFigureSums(
	val replies: Long,
	val evalCount: Long,
	val thinkingChars: Long,
	val contentChars: Long
) {
	companion object {
		/** No replies. */
		val ZERO: ReplyFigureSums = ReplyFigureSums(0L, 0L, 0L, 0L)
	}
}

/**
 * What a run's Ollama `/api/chat` replies said about their size (Issue #1635, the thinking and content tokens of
 * SP11.5): per reply Ollama reports one `eval_count` for thinking and content together, and the record keeps the
 * character lengths of the `thinking` and `content` fields beside it, never an estimated token split. Held as a
 * distribution per run and as sums per silent-cycle cause, so the size of the run JSON stays bounded.
 *
 * @property replies How many replies the run's cycles made (acting cycles included).
 * @property evalCount The distribution of `eval_count` over the replies that carried one; `null` when none did.
 * @property thinkingChars The distribution of the `thinking` lengths; `null` when there was no reply.
 * @property contentChars The distribution of the `content` lengths; `null` when there was no reply.
 * @property bySilentCycleCause The replies of the silent cycles summed by [SilentCycleCause] name, every cause of
 *   the current schema present.
 */
@Serializable
data class OllamaReplyStats(
	val replies: Long,
	val evalCount: ReplyFigureDistribution?,
	val thinkingChars: ReplyFigureDistribution?,
	val contentChars: ReplyFigureDistribution?,
	val bySilentCycleCause: Map<String, ReplyFigureSums>
)

/**
 * Collects the [OllamaReplyFacts] of a run's cycles into an [OllamaReplyStats] (Issue #1635). Thread-safe: cycles
 * are recorded from the driver thread while a snapshot may be taken from any thread.
 */
internal class OllamaReplyStatsAccumulator {
	private val evalCounts = ConcurrentLinkedQueue<Long>()
	private val thinkingChars = ConcurrentLinkedQueue<Long>()
	private val contentChars = ConcurrentLinkedQueue<Long>()
	private val sumsByCause: Map<SilentCycleCause, Array<AtomicLong>> =
		ConcurrentHashMap<SilentCycleCause, Array<AtomicLong>>().apply {
			SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).forEach {
				put(it, Array(SUM_FIELDS) { AtomicLong(0L) })
			}
		}

	/** Records the replies of one cycle; [cause] is its silent-cycle cause, `null` for an acting cycle. */
	fun record(
		replies: List<OllamaReplyFacts>,
		cause: SilentCycleCause?
	) {
		replies.forEach { reply ->
			reply.evalCount?.let { evalCounts.add(it.toLong()) }
			thinkingChars.add(reply.thinkingChars.toLong())
			contentChars.add(reply.contentChars.toLong())
		}
		val sums = cause?.let { sumsByCause[it] } ?: return
		sums[REPLIES].addAndGet(replies.size.toLong())
		sums[EVAL].addAndGet(replies.sumOf { (it.evalCount ?: 0).toLong() })
		sums[THINKING].addAndGet(replies.sumOf { it.thinkingChars.toLong() })
		sums[CONTENT].addAndGet(replies.sumOf { it.contentChars.toLong() })
	}

	/** The stats recorded so far. */
	fun snapshot(): OllamaReplyStats {
		val thinking = thinkingChars.toList()
		return OllamaReplyStats(
			replies = thinking.size.toLong(),
			evalCount = ReplyFigureDistribution.of(evalCounts.toList()),
			thinkingChars = ReplyFigureDistribution.of(thinking),
			contentChars = ReplyFigureDistribution.of(contentChars.toList()),
			bySilentCycleCause =
				SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).associate { cause ->
					val sums = sumsByCause.getValue(cause)
					cause.name to
						ReplyFigureSums(sums[REPLIES].get(), sums[EVAL].get(), sums[THINKING].get(), sums[CONTENT].get())
				}
		)
	}

	private companion object {
		const val REPLIES = 0
		const val EVAL = 1
		const val THINKING = 2
		const val CONTENT = 3
		const val SUM_FIELDS = 4
	}
}
