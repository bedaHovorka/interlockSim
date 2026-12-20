/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1714 review round): only a server failure feeds the circuit breaker, and a cycle the server answered
 * records a success.
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import ai.koog.agents.core.agent.entity.AIAgentNodeBase
import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import ai.koog.agents.core.agent.exception.AIAgentStuckInTheNodeException
import assertk.assertThat
import assertk.assertions.isEqualTo
import io.mockk.mockk
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

/**
 * The existing tests start from a fresh breaker, where a success and no breaker call look the same. These scripts put
 * failures in the breaker first, so they show that a cycle the server answered resets the run of failures (Issue
 * #1714, F1). A cycle without an emission that throws is retried once, so each such cycle takes two scripted calls.
 */
@DisplayName("Only server failures feed the circuit breaker (Issue #1714)")
class ServerFailureBreakerTest {
	/** The causes of a cycle the server answered, each with the exception the agent throws for it. */
	enum class AnsweredFailure(
		val cause: SilentCycleCause,
		val exception: () -> Throwable
	) {
		PARSE_ERROR(
			SilentCycleCause.PARSE_ERROR,
			{ IllegalStateException("${InferenceFailureClassifier.OLLAMA_TOOL_PARSE_ERROR}: raw='{bad'") }
		),
		NO_TOOL_CALL(SilentCycleCause.NO_TOOL_CALL, {
			AIAgentStuckInTheNodeException(mockk<AIAgentNodeBase<*, *>>(relaxed = true), "")
		}),
		ITERATIONS_EXHAUSTED(SilentCycleCause.ITERATIONS_EXHAUSTED, { AIAgentMaxNumberOfIterationsReachedException(3) })
	}

	private val timeout: suspend () -> Unit = { delay(2_000) }

	private fun failing(failure: AnsweredFailure): suspend () -> Unit = { throw failure.exception() }

	@ParameterizedTest
	@EnumSource(AnsweredFailure::class)
	fun `an answered failure between timeouts resets the run, so the breaker stays closed`(failure: AnsweredFailure) {
		val run =
			scriptedAgentRun(
				listOf(timeout, timeout, failing(failure), failing(failure), timeout),
				cycles = 4,
				emit = false
			)

		val breaker = run.adapter.circuitBreaker
		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.CLOSED)
		assertThat(breaker.openCount).isEqualTo(0L)
		assertThat(breaker.consecutiveFailures, name = "only the last timeout counts").isEqualTo(1)
		assertThat(
			run.recorder
				.snapshot()
				.silentCyclesByCause
				?.get(failure.cause.name)
		).isEqualTo(1L)
	}

	@ParameterizedTest
	@EnumSource(AnsweredFailure::class)
	fun `a half-open probe that the server answered closes the breaker`(failure: AnsweredFailure) {
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = PROBE_COOLDOWN_SECONDS)
		breaker.recordFailure(SCRIPTED_SIM_TIME - PROBE_COOLDOWN_SECONDS)

		scriptedAgentRun(listOf(failing(failure), failing(failure)), cycles = 1, emit = false, circuitBreaker = breaker)

		assertThat(breaker.state).isEqualTo(LlmCircuitBreaker.State.CLOSED)
		assertThat(breaker.openCount, name = "opened once by hand, never again").isEqualTo(1L)
	}

	@ParameterizedTest
	@EnumSource(ServerFailure::class)
	fun `three server failures after their retry open the breaker`(failure: ServerFailure) {
		val calls =
			List<suspend () -> Unit>(LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD * 2) { { throw failure.exception() } }

		val run = scriptedAgentRun(calls, cycles = LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD, emit = false)

		assertThat(run.adapter.circuitBreaker.state).isEqualTo(LlmCircuitBreaker.State.OPEN)
		assertThat(
			run.recorder
				.snapshot()
				.silentCyclesByCause
				?.get(failure.cause.name)
		).isEqualTo(LlmCircuitBreaker.DEFAULT_FAILURE_THRESHOLD.toLong())
	}

	/** The server failures an exception names, each with the exception the agent throws for it. */
	enum class ServerFailure(
		val cause: SilentCycleCause,
		val exception: () -> Throwable
	) {
		TRANSPORT(SilentCycleCause.TRANSPORT, { IOException("Connection reset") }),
		EXCEPTION(SilentCycleCause.EXCEPTION, { IllegalStateException("unexpected agent failure") })
	}

	private companion object {
		const val PROBE_COOLDOWN_SECONDS = 5.0
	}
}
