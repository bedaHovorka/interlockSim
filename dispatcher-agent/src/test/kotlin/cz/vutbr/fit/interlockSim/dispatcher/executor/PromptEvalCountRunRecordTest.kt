/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.ollama.client.ContextWindowStrategy
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.ReplyFigureDistribution
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The prompt tokens of each `/api/chat` call reach the run record (Issue #1637, SP11.6): the dispatcher reads
 * `prompt_eval_count` from Ollama's own reply, never through a proxy, and the run JSON gets its p50, p95 and max,
 * the calls with `prompt_eval_count + eval_count >= num_ctx` (a context shift) and the largest such sum.
 */
class PromptEvalCountRunRecordTest {
	private companion object {
		const val MODEL_NAME = "qwen2.5:7b-instruct"
		const val CONTEXT_LENGTH = 32_768L
		const val NUM_CTX = 16_384L
	}

	private lateinit var server: MockWebServer
	private val chatReplies = ConcurrentLinkedQueue<String>()

	@BeforeEach
	fun setUp() {
		server = MockWebServer()
		server.dispatcher =
			object : Dispatcher() {
				override fun dispatch(request: RecordedRequest): MockResponse =
					MockResponse()
						.setResponseCode(200)
						.setBody(if (request.path == "/api/chat") checkNotNull(chatReplies.poll()) else "{}")
						.setHeader("Content-Type", "application/json")
			}
		server.start()
	}

	@AfterEach
	fun tearDown() {
		server.shutdown()
	}

	private fun chatReply(
		promptEvalCount: Int,
		evalCount: Int
	): String =
		"""{"model":"$MODEL_NAME","message":{"role":"assistant","content":"done"},""" +
			""""done":true,"done_reason":"stop","prompt_eval_count":$promptEvalCount,"eval_count":$evalCount}"""

	/** Runs one cycle of [calls] `/api/chat` calls through the module's own client and returns what it observed. */
	private fun cycle(vararg calls: Pair<Int, Int>): OllamaCycleReplies {
		val replies = OllamaCycleReplies()
		calls.forEach { (promptEval, eval) -> chatReplies.add(chatReply(promptEval, eval)) }
		val client =
			cancellableOllamaClient(
				baseUrl = server.url("/").toString().trimEnd('/'),
				contextWindowStrategy = ContextWindowStrategy.Companion.None
			)
		try {
			runBlocking {
				withContext(replies) {
					repeat(calls.size) {
						client.execute(
							prompt("prompt-eval-1637") { user("Hello") },
							OllamaModelFactory.toolCapableModel(MODEL_NAME, CONTEXT_LENGTH),
							emptyList()
						)
					}
				}
			}
		} finally {
			client.close()
		}
		return replies
	}

	@Test
	fun `each reply's prompt_eval_count reaches the reply facts in arrival order`() {
		val replies = cycle(1_000 to 50, 1_200 to 60)

		assertThat(replies.replyFacts.map { it.promptEvalCount }).containsExactly(1_000, 1_200)
	}

	@Test
	fun `the run record carries the prompt-token distribution and the context shifts of a scripted sequence`() {
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "prompt-eval-1637",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.0, 3, MODEL_NAME, null),
				modelProfileProvider = {
					ModelProfileRecord(tag = MODEL_NAME, modelfileSha256 = null, numPredict = null, numCtx = NUM_CTX)
				}
			)
		// Cycle 1 makes two calls; cycle 3 hits the window (15,000 + 1,400 = 16,400 >= 16,384); a sum of exactly
		// num_ctx counts too (16,000 + 384).
		listOf(
			cycle(1_000 to 50, 1_200 to 60),
			cycle(3_000 to 100),
			cycle(15_000 to 1_400),
			cycle(900 to 20, 16_000 to 384)
		).forEachIndexed { index, replies ->
			recorder.onTick(TickRecord(TickOutcome.LLM_ACTIONS, index.toDouble(), ollamaReplies = replies.replyFacts))
		}

		val stats = checkNotNull(recorder.snapshot().ollamaReplyStats)

		// Six calls: sorted 900, 1,000, 1,200, 3,000, 15,000, 16,000 — nearest rank p50 = 3rd, p95 = 6th.
		assertThat(stats.promptEvalCount).isEqualTo(ReplyFigureDistribution(p50 = 1_200L, p95 = 16_000L, max = 16_000L))
		assertThat(stats.contextShiftCalls).isEqualTo(2L)
		assertThat(stats.maxPromptPlusEvalCount).isEqualTo(16_400L)
	}

	@Test
	fun `without a known num_ctx the context shifts are absent, never a measured zero`() {
		val recorder =
			DefaultDispatcherRunRecorder(
				runId = "prompt-eval-1637-no-ctx",
				arm = DispatcherArm.LLM_TOOL_CALLING,
				params = RunParameters(0L, 0, 0.0, 3, MODEL_NAME, null)
			)
		recorder.onTick(TickRecord(TickOutcome.LLM_ACTIONS, 0.0, ollamaReplies = cycle(20_000 to 10).replyFacts))

		val stats = checkNotNull(recorder.snapshot().ollamaReplyStats)

		assertThat(stats.contextShiftCalls).isEqualTo(null)
		assertThat(stats.maxPromptPlusEvalCount).isEqualTo(20_010L)
	}
}
