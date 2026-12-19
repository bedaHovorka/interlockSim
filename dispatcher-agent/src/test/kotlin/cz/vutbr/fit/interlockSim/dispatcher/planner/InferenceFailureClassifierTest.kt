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

import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaReplyObserver
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.net.ConnectException

/**
 * The rules of [InferenceFailureClassifier] (Issue #1635) on hand-built exceptions; the wire shapes Koog 1.1.1
 * really throws are pinned end to end by `SilentCycleCauseScriptedTest`.
 */
@DisplayName("An inference failure is classified by its exception (Issue #1635)")
class InferenceFailureClassifierTest {
	private fun classify(
		failure: Throwable,
		replies: OllamaCycleReplies? = null
	) = InferenceFailureClassifier.classify(failure, replies)

	@Test
	fun `exhausted iterations, also wrapped, are ITERATIONS_EXHAUSTED`() {
		assertThat(classify(AIAgentMaxNumberOfIterationsReachedException(3)))
			.isEqualTo(SilentCycleCause.ITERATIONS_EXHAUSTED)
		assertThat(classify(IllegalStateException("agent failed", AIAgentMaxNumberOfIterationsReachedException(3))))
			.isEqualTo(SilentCycleCause.ITERATIONS_EXHAUSTED)
	}

	@Test
	fun `a refused connection anywhere in the cause chain is TRANSPORT`() {
		assertThat(classify(ConnectException("Connection refused"))).isEqualTo(SilentCycleCause.TRANSPORT)
		assertThat(classify(RuntimeException("client", ConnectException("Connection refused"))))
			.isEqualTo(SilentCycleCause.TRANSPORT)
	}

	@Test
	fun `Ollama's own tool-call parse error is PARSE_ERROR, not a transport failure`() {
		val body = """Status code: 500 {"error":"error parsing tool call: raw='{bad'"}"""
		assertThat(classify(RuntimeException(body))).isEqualTo(SilentCycleCause.PARSE_ERROR)
	}

	@Test
	fun `a decoding failure is PARSE_ERROR, or TRANSPORT when the cycle saw a broken reply envelope`() {
		val castFailure = runCatching { JsonPrimitive("{bad").jsonObject }.exceptionOrNull()!!
		assertThat(classify(castFailure)).isEqualTo(SilentCycleCause.PARSE_ERROR)
		assertThat(classify(SerializationException("bad arguments"))).isEqualTo(SilentCycleCause.PARSE_ERROR)

		val broken = OllamaCycleReplies()
		OllamaReplyObserver.observe("", broken)
		assertThat(classify(SerializationException("EOF"), broken)).isEqualTo(SilentCycleCause.TRANSPORT)
	}

	/**
	 * The retry of a cycle reuses its [OllamaCycleReplies]: a broken first envelope must not turn the retry's bad
	 * tool-call arguments into a transport failure. The flag describes the latest reply.
	 */
	@Test
	fun `a parsed reply after a broken envelope makes a decoding failure PARSE_ERROR again`() {
		val replies = OllamaCycleReplies()
		OllamaReplyObserver.observe("", replies)
		OllamaReplyObserver.observe("""{"message":{"role":"assistant","content":""},"done_reason":"stop"}""", replies)

		assertThat(classify(SerializationException("bad arguments"), replies)).isEqualTo(SilentCycleCause.PARSE_ERROR)
	}

	@Test
	fun `any other exception stays the catch-all EXCEPTION`() {
		assertThat(classify(IllegalStateException("boom"))).isEqualTo(SilentCycleCause.EXCEPTION)
		assertThat(classify(IllegalArgumentException("not from kotlinx.serialization")))
			.isEqualTo(SilentCycleCause.EXCEPTION)
	}
}
