/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1714, F1 and F2 of the #1630 findings ruling): cycles that fail after a partial emission.
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import io.mockk.mockk
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * A cycle that posted an action and then failed keeps its LLM_ACTIONS (or LLM_NO_OP) classification (#1058), but the
 * run record now counts it by cause in `cyclesFailedAfterEmissionByCause`, `cyclesTimedOut` counts its deadline miss,
 * and `llmSuccessRate` leaves it out (Issue #1714, F2). Its breaker outcome follows F1: only a server failure feeds
 * the breaker.
 */
@DisplayName("Cycles that fail after a partial emission are counted by cause (Issue #1714)")
class FailedAfterEmissionCountTest {
	@Test
	fun `one partial emission followed by a timeout counts one timed-out cycle and one cause`() {
		val snapshot = scriptedAgentRun(listOf({ delay(2_000) })).recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.ticksByOutcome[TickOutcome.LLM_ACTIONS.name], name = "still LLM_ACTIONS").isEqualTo(1L)
		assertThat(snapshot.cyclesTimedOut).isEqualTo(1L)
		val byCause = checkNotNull(snapshot.cyclesFailedAfterEmissionByCause)
		assertThat(byCause.values.sum(), name = "failed-after-emission cycles").isEqualTo(1L)
		assertThat(byCause[SilentCycleCause.TIMEOUT.name]).isEqualTo(1L)
		assertThat(snapshot.llmSuccessRate, name = "the failed cycle is no success").isEqualTo(0.0)
		assertThat(checkNotNull(snapshot.silentCyclesByCause).values.sum(), name = "no silent cycle").isEqualTo(0L)
	}

	@Test
	fun `a failed cycle after an emission leaves the silent-cycle sums unchanged and the success rate counts the rest`() {
		val snapshot =
			scriptedAgentRun(
				listOf(
					{ delay(2_000) },
					{ throw AIAgentMaxNumberOfIterationsReachedException(3) },
					{}
				)
			).recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.ticksByOutcome[TickOutcome.LLM_ACTIONS.name]).isEqualTo(3L)
		assertThat(snapshot.silentCyclesByCause)
			.isEqualTo(SilentCycleCause.countsFrom(snapshot.ticksByOutcome, snapshot.timeoutNoOpByCause))
		assertThat(checkNotNull(snapshot.silentCyclesByCause).values.sum()).isEqualTo(0L)
		val byCause = checkNotNull(snapshot.cyclesFailedAfterEmissionByCause).filterValues { it > 0L }
		assertThat(byCause).isEqualTo(
			mapOf(SilentCycleCause.TIMEOUT.name to 1L, SilentCycleCause.ITERATIONS_EXHAUSTED.name to 1L)
		)
		assertThat(snapshot.cyclesTimedOut).isEqualTo(1L)
		assertThat(snapshot.llmSuccessRate, name = "one success of three cycles").isEqualTo(1.0 / 3.0)
	}

	@Test
	fun `an exhausted loop after an emission records a breaker success and a timeout a failure`() {
		val exhausted = scriptedAgentRun(listOf({ throw AIAgentMaxNumberOfIterationsReachedException(3) }))
		assertThat(exhausted.adapter.circuitBreaker.consecutiveFailures, name = "exhausted").isEqualTo(0)

		val timedOut = scriptedAgentRun(listOf({ delay(2_000) }))
		assertThat(timedOut.adapter.circuitBreaker.consecutiveFailures, name = "timed out").isEqualTo(1)
	}

	@Test
	fun `a rule-based run carries no failed-after-emission figure`() {
		val snapshot =
			DefaultDispatcherRunRecorder(
				"rule",
				DispatcherArm.RULE_BASED,
				SCRIPTED_RUN_PARAMS
			).finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.cyclesFailedAfterEmissionByCause).isEqualTo(null)
	}

	@Test
	fun `the live metrics leave a failed cycle after an emission out of the success count, as the run JSON does`() {
		val run = scriptedAgentRun(listOf({ delay(2_000) }, {}))
		val snapshot = run.recorder.finish(RunEndCause.NATURAL_COMPLETION)
		val live = run.measuring.getMetricsSnapshot()

		assertThat(live.fallbackCount, name = "the failed cycle is a fallback").isEqualTo(1L)
		assertThat(live.failedAfterEmissionSuccessCount).isEqualTo(1L)
		assertThat(live.ollamaSuccessRate, name = "live rate equals the run JSON rate").isEqualTo(snapshot.llmSuccessRate)
		assertThat(snapshot.llmSuccessRate).isEqualTo(0.5)
	}

	@Test
	fun `the SP2c21 recorder does not count a failed cycle after an emission as valid`() {
		val inner = mockk<DispatcherPlanner>()
		val recorder = Sp2c21MetricsRecorder(inner = inner, oracle = mockk<Dispatcher>())
		recorder.onTick(
			TickRecord(TickOutcome.LLM_ACTIONS, SCRIPTED_SIM_TIME, failedAfterEmissionCause = SilentCycleCause.TIMEOUT),
			tickIdx = 0L
		)
		recorder.onTick(TickRecord(TickOutcome.LLM_ACTIONS, SCRIPTED_SIM_TIME + 1.0), tickIdx = 1L)

		assertThat(recorder.getMetricsSnapshot().validAt1).isEqualTo(0.5)
	}

	@Test
	fun `a cut after an emission counts under THINKING_TRUNCATED and is no success`() {
		val run = scriptedAgentRun(listOf({ check(markCycleCut()) { "the adapter installed no replies sink" } }))
		val snapshot = run.recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.ticksByOutcome[TickOutcome.LLM_ACTIONS.name], name = "still LLM_ACTIONS").isEqualTo(1L)
		assertThat(snapshot.generationCutCycles).isEqualTo(1L)
		assertThat(checkNotNull(snapshot.cyclesFailedAfterEmissionByCause).filterValues { it > 0L })
			.isEqualTo(mapOf(SilentCycleCause.THINKING_TRUNCATED.name to 1L))
		assertThat(snapshot.cyclesTimedOut, name = "a cut is no deadline miss").isEqualTo(0L)
		assertThat(snapshot.llmSuccessRate).isEqualTo(0.0)
		assertThat(run.adapter.circuitBreaker.consecutiveFailures, name = "a cut stays a breaker failure").isEqualTo(1)
	}

	@Test
	fun `a tick refuses a failed-after-emission cause outside the list or on a silent cycle`() {
		assertFailure {
			TickRecord(TickOutcome.LLM_ACTIONS, SCRIPTED_SIM_TIME, failedAfterEmissionCause = SilentCycleCause.BREAKER_OPEN)
		}.isInstanceOf(IllegalArgumentException::class)
		assertFailure {
			TickRecord(
				TickOutcome.TIMEOUT_NOOP,
				SCRIPTED_SIM_TIME,
				timeoutNoOpCause = TimeoutNoOpCause.DEADLINE_MISS,
				failedAfterEmissionCause = SilentCycleCause.TIMEOUT
			)
		}.isInstanceOf(IllegalArgumentException::class)
	}

	/**
	 * Copilot finding of the #1721 review: a snapshot copied the outcome buckets first and read the
	 * failed-after-emission correction later, so a tick landing between the two reads was subtracted without
	 * being in the copied buckets, and the success count went negative. Every tick here is such a tick, so a
	 * torn read shows as a negative rate.
	 */
	@Test
	@Timeout(60, unit = TimeUnit.SECONDS)
	fun `concurrent snapshots never see a negative success rate`() {
		val recorder = DefaultDispatcherRunRecorder("race", DispatcherArm.LLM_TOOL_CALLING, SCRIPTED_RUN_PARAMS)
		val script = failedAfterEmissionScript()

		val observation =
			observeWhile(
				snapshot = recorder::snapshot,
				isTorn = { it.llmSuccessRate < 0.0 || it.actionableTickRate < 0.0 }
			) {
				script.forEach { recorder.onTick(it) }
				recorder.finish(RunEndCause.MANUAL_STOP)
			}

		val tornRates = observation.firstTorn?.let { it.llmSuccessRate to it.actionableTickRate }
		assertThat(tornRates, name = "rates of the first negative snapshot").isNull()
		assertThat(observation.observations).isGreaterThan(0L)
		val frozen = observation.result
		assertThat(frozen.totalTicks).isEqualTo(STRESS_TICKS.toLong())
		assertThat(frozen.llmSuccessRate).isEqualTo(0.0)
		assertThat(checkNotNull(frozen.cyclesFailedAfterEmissionByCause)[SilentCycleCause.TIMEOUT.name])
			.isEqualTo(STRESS_TICKS.toLong())
	}

	/** The live-metric twin of the stress above: a torn read would trip the snapshot's own `init` check. */
	@Test
	@Timeout(60, unit = TimeUnit.SECONDS)
	fun `concurrent live-metric snapshots never break their invariant`() {
		val measuring = MeasuringPlanAdapter(mockk<KoogAgentPlanAdapter>(relaxed = true))
		val script = failedAfterEmissionScript()

		val observation =
			observeWhile(
				snapshot = { runCatching { measuring.getMetricsSnapshot() } },
				isTorn = { it.isFailure || it.getOrThrow().ollamaSuccessCount < 0L }
			) {
				script.forEach { measuring.onTick(it) }
				measuring.getMetricsSnapshot()
			}

		assertThat(observation.firstTorn?.exceptionOrNull()?.message, name = "first broken snapshot").isNull()
		assertThat(observation.observations).isGreaterThan(0L)
		assertThat(observation.result.failedAfterEmissionSuccessCount).isEqualTo(STRESS_TICKS.toLong())
		assertThat(observation.result.ollamaSuccessCount).isEqualTo(0L)
	}

	private companion object {
		const val STRESS_TICKS = 20_000

		/** LLM_ACTIONS ticks that each failed after their emission: every one is subtracted from the success count. */
		fun failedAfterEmissionScript(): List<TickRecord> =
			List(STRESS_TICKS) { i ->
				TickRecord(
					TickOutcome.LLM_ACTIONS,
					simTime = (i + 1).toDouble(),
					failedAfterEmissionCause = SilentCycleCause.TIMEOUT
				)
			}
	}
}
