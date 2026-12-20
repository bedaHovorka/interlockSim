/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1714 review round): a KoogAgentPlanAdapter run on a scripted agent, shared by the failed-after-emission
 * and the breaker tests.
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import java.time.Duration

/** The run parameters every scripted run records. */
internal val SCRIPTED_RUN_PARAMS =
	RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)

/** The simulation time of every scripted cycle's observation. */
internal const val SCRIPTED_SIM_TIME = 10.0

private val scriptedObservation =
	DispatchObservation(
		snapshot = SimulationSnapshot.EMPTY.copy(simTime = SCRIPTED_SIM_TIME),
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

/**
 * A finished scripted run: the adapter (with its breaker), the run recorder and the live metrics, all fed by the
 * adapter's ticks.
 */
internal class ScriptedAgentRun(
	val adapter: KoogAgentPlanAdapter,
	val recorder: DefaultDispatcherRunRecorder,
	val measuring: MeasuringPlanAdapter
)

/**
 * Runs [cycles] cycles of a [KoogAgentPlanAdapter] whose agent works through [calls]: each `decideAsync` call takes
 * the next step (a cycle without an emission that throws is retried once, so it takes two steps). With [emit] every
 * call first emits an approval, so a failing step is a failure after a partial emission.
 */
internal fun scriptedAgentRun(
	calls: List<suspend () -> Unit>,
	cycles: Int = calls.size,
	emit: Boolean = true,
	inferenceTimeout: Duration = Duration.ofMillis(100),
	circuitBreaker: LlmCircuitBreaker = LlmCircuitBreaker()
): ScriptedAgentRun {
	val sinkHolder = SinkHolder()
	val script = ArrayDeque(calls)
	val agent = mockk<KoogDispatchAgent>()
	coEvery { agent.decideAsync(any()) } coAnswers {
		if (emit) sinkHolder.emit(DispatchAction.ApproveTrain("T-1"))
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
			sinkHolder,
			circuitBreaker = circuitBreaker
		)
	val measuring = MeasuringPlanAdapter(adapter)
	val recorder = DefaultDispatcherRunRecorder("scripted", DispatcherArm.LLM_TOOL_CALLING, SCRIPTED_RUN_PARAMS)
	adapter.addTickListener(PlannerTickListener { recorder.onTick(it) })
	recorder.recordCommandStream(emptyStream, undrainedCycles = 0L, refusedAtTranslation = emptySet())
	repeat(cycles) { runBlocking { adapter.plan(scriptedObservation) } }
	return ScriptedAgentRun(adapter, recorder, measuring)
}

/** Marks the cycle's replies cut, as the reply observer would; returns whether the adapter installed them. */
internal suspend fun markCycleCut(): Boolean {
	val replies = currentCoroutineContext()[OllamaCycleReplies] ?: return false
	replies.record(doneReason = "length", evalCount = 2048)
	return true
}
