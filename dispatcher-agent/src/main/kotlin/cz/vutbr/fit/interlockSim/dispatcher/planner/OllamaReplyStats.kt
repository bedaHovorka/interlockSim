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
 * @property replies How many replies the run's cycles made (acting cycles included). A body that fails JSON-object
 *   parsing adds no reply; it only sets the malformed flag (see the cycle-sink KDoc of `OllamaReplyObserver`), so
 *   `replies` counts observed-and-parsed replies.
 * @property evalCount The distribution of `eval_count` over the replies that carried one; `null` when none did.
 * @property thinkingChars The distribution of the `thinking` lengths; `null` when there was no reply.
 * @property contentChars The distribution of the `content` lengths; `null` when there was no reply.
 * @property bySilentCycleCause The replies of the silent cycles summed by [SilentCycleCause] name, every cause of
 *   the current schema present.
 * @property promptEvalCount The distribution of `prompt_eval_count` over the replies that carried one (Issue #1637):
 *   the prompt tokens of each call as Ollama reports them; `null` when none did.
 * @property contextShiftCalls The calls whose `prompt_eval_count + eval_count` reached the run's `num_ctx` (Ollama
 *   shifts the context window then); `null` when the run's `num_ctx` is unknown (no model profile), never a
 *   measured zero.
 * @property maxPromptPlusEvalCount The largest `prompt_eval_count + eval_count` of one call; `null` when no reply
 *   carried a `prompt_eval_count`.
 */
@Serializable
data class OllamaReplyStats(
	val replies: Long,
	val evalCount: ReplyFigureDistribution?,
	val thinkingChars: ReplyFigureDistribution?,
	val contentChars: ReplyFigureDistribution?,
	val bySilentCycleCause: Map<String, ReplyFigureSums>,
	val promptEvalCount: ReplyFigureDistribution? = null,
	val contextShiftCalls: Long? = null,
	val maxPromptPlusEvalCount: Long? = null
)

/**
 * Collects the [OllamaReplyFacts] of a run's cycles into an [OllamaReplyStats] (Issue #1635). Thread-safe: cycles
 * are recorded from the driver thread while a snapshot may be taken from any thread. [record] and [snapshot] share
 * one lock, so a snapshot never mixes figures from before and after one cycle's record.
 */
internal class OllamaReplyStatsAccumulator {
	private val lock = Any()
	private val evalCounts = mutableListOf<Long>()
	private val thinkingChars = mutableListOf<Long>()
	private val contentChars = mutableListOf<Long>()

	// Issue #1637: per call, prompt_eval_count and its sum with eval_count (the latter only when the former is known).
	private val promptEvalCounts = mutableListOf<Long>()
	private val promptPlusEvalCounts = mutableListOf<Long>()
	private val sumsByCause: Map<SilentCycleCause, LongArray> =
		SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).associateWith { LongArray(SUM_FIELDS) }

	/** Records the replies of one cycle; [cause] is its silent-cycle cause, `null` for an acting cycle. */
	fun record(
		replies: List<OllamaReplyFacts>,
		cause: SilentCycleCause?
	) {
		synchronized(lock) {
			replies.forEach { reply ->
				reply.evalCount?.let { evalCounts.add(it.toLong()) }
				thinkingChars.add(reply.thinkingChars.toLong())
				contentChars.add(reply.contentChars.toLong())
				reply.promptEvalCount?.let { prompt ->
					promptEvalCounts.add(prompt.toLong())
					promptPlusEvalCounts.add(prompt.toLong() + (reply.evalCount ?: 0))
				}
			}
			val sums = cause?.let { sumsByCause[it] } ?: return
			sums[REPLIES] += replies.size.toLong()
			sums[EVAL] += replies.sumOf { (it.evalCount ?: 0).toLong() }
			sums[THINKING] += replies.sumOf { it.thinkingChars.toLong() }
			sums[CONTENT] += replies.sumOf { it.contentChars.toLong() }
		}
	}

	/**
	 * The stats recorded so far; [numCtx] is the run's context window (`num_ctx` of its model profile), `null` when
	 * unknown, which leaves [OllamaReplyStats.contextShiftCalls] absent.
	 */
	fun snapshot(numCtx: Long? = null): OllamaReplyStats =
		synchronized(lock) {
			OllamaReplyStats(
				replies = thinkingChars.size.toLong(),
				evalCount = ReplyFigureDistribution.of(evalCounts.toList()),
				thinkingChars = ReplyFigureDistribution.of(thinkingChars.toList()),
				contentChars = ReplyFigureDistribution.of(contentChars.toList()),
				bySilentCycleCause =
					SilentCycleCause.carriedAt(DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION).associate { cause ->
						val sums = sumsByCause.getValue(cause)
						cause.name to ReplyFigureSums(sums[REPLIES], sums[EVAL], sums[THINKING], sums[CONTENT])
					},
				promptEvalCount = ReplyFigureDistribution.of(promptEvalCounts.toList()),
				contextShiftCalls = numCtx?.let { window -> promptPlusEvalCounts.count { it >= window }.toLong() },
				maxPromptPlusEvalCount = promptPlusEvalCounts.maxOrNull()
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
