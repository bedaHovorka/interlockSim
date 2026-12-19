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
import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * A cycle that posted an action and then failed keeps its LLM_ACTIONS (or LLM_NO_OP) classification (#1058), but the
 * run record now counts it by cause in `cyclesFailedAfterEmissionByCause`, `cyclesTimedOut` counts its deadline miss,
 * and `llmSuccessRate` leaves it out (Issue #1714, F2). Its breaker outcome follows F1: only a server failure feeds
 * the breaker.
 */
@DisplayName("Cycles that fail after a partial emission are counted by cause (Issue #1714)")
class FailedAfterEmissionCountTest {
	private val params =
		RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	private val emptyStream =
		CommandStreamRecording(
			header =
				ReplayHeader(
					RunRecordJsonWriter.SCHEMA_VERSION,
					"0.7.0",
					1L,
					0.1,
					"hash",
					1.0,
					2,
					"development",
					"jvm",
					IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS
				),
			requestedEndTime = 60.0,
			trains = emptyList(),
			commands = emptyList(),
			outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
		)

	/** The cycles the scripted agent runs, in order; each one emits an approval and then does what it says. */
	private class Run(
		val adapter: KoogAgentPlanAdapter,
		val recorder: DefaultDispatcherRunRecorder
	)

	private fun run(
		cycles: List<suspend () -> Unit>,
		inferenceTimeout: Duration = Duration.ofMillis(100)
	): Run {
		val sinkHolder = SinkHolder()
		val script = ArrayDeque(cycles)
		val agent = mockk<KoogDispatchAgent>()
		coEvery { agent.decideAsync(any()) } coAnswers {
			sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
			script.removeFirst().invoke()
			emptyList()
		}
		val factory = mockk<KoogAgentFactory>()
		coEvery { factory.createAgent(any()) } returns agent
		val adapter =
			KoogAgentPlanAdapter(
				factory,
				mockk<DefaultSimulationContext>(),
				inferenceTimeout,
				CorrelationCycleCounter(),
				sinkHolder
			)
		val recorder = DefaultDispatcherRunRecorder("failed-after-emission", DispatcherArm.LLM_TOOL_CALLING, params)
		adapter.addTickListener(PlannerTickListener { recorder.onTick(it) })
		recorder.recordCommandStream(emptyStream, undrainedCycles = 0L, refusedAtTranslation = emptySet())
		repeat(cycles.size) { runBlocking { adapter.plan(observation) } }
		return Run(adapter, recorder)
	}

	@Test
	fun `one partial emission followed by a timeout counts one timed-out cycle and one cause`() {
		val snapshot = run(listOf({ delay(2_000) })).recorder.finish(RunEndCause.NATURAL_COMPLETION)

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
			run(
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
		val exhausted = run(listOf({ throw AIAgentMaxNumberOfIterationsReachedException(3) }))
		assertThat(exhausted.adapter.circuitBreaker.consecutiveFailures, name = "exhausted").isEqualTo(0)

		val timedOut = run(listOf({ delay(2_000) }))
		assertThat(timedOut.adapter.circuitBreaker.consecutiveFailures, name = "timed out").isEqualTo(1)
	}

	@Test
	fun `a rule-based run carries no failed-after-emission figure`() {
		val snapshot =
			DefaultDispatcherRunRecorder("rule", DispatcherArm.RULE_BASED, params).finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.cyclesFailedAfterEmissionByCause).isEqualTo(null)
	}
}
