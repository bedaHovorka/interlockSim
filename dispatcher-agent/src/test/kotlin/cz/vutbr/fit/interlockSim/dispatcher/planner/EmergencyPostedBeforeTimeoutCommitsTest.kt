/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.EmergencyChannel
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.dispatcher.EmergencyPoster
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.CancelRouteByIdTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.EMERGENCY_ENTERED
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2NoOpTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.coroutines.coroutineContext

/**
 * `EmergencyPostedBeforeTimeoutCommitsTest` (traffic-simulation-expert ruling on `TIMEOUT_WITH_EMERGENCY`, option
 * (b), pins 1-9; Issue #1484): a cycle whose tool posted an emergency command and that then hit its deadline is
 * [TickOutcome.TIMEOUT_WITH_EMERGENCY], never a silent cycle (no rule fallback exists since #1413), and the
 * emergency command commits at its D with author `LLM`. The fake [KoogDispatchAgent] posts through the real
 * [EmergencyPoster] to a real [EmergencyCommandQueue] inside `decideAsync` and then suspends past the inference
 * timeout (the real `withTimeout`). No V1 tool can post (SP11, R34), so the fake agent is the honest producer.
 */
class EmergencyPostedBeforeTimeoutCommitsTest {
	/** The published tick the queue stamps P from. */
	@Volatile
	private var published = 7L

	private val queue = EmergencyCommandQueue { published }
	private val modeState = DispatcherModeState()
	private val poster = EmergencyPoster(queue, modeState)
	private val circuitBreaker = LlmCircuitBreaker()
	private val ticks = mutableListOf<TickRecord>()
	private val recorder =
		DefaultDispatcherRunRecorder(
			runId = "emergency-timeout",
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params = RunParameters(0L, 0, 0.28, 3, "qwen2.5:7b-instruct", null)
		)

	/** A queued train: the station is not idle, so a silent ending is a real silent cycle, not an idle no-op. */
	private val observation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY.copy(simTime = 10.0),
			unapprovedTrains = listOf(QueuedTrainObservation("Train #1", "A", "B")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	private val llmCancel = LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L)

	/** A fake agent whose cycle runs [body] and then waits past the deadline. */
	private fun agent(
		timesOut: Boolean = true,
		body: suspend () -> Unit
	): KoogDispatchAgent {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			body()
			if (timesOut) delay(DEADLINE_EXCEEDED_MS)
			emptyList()
		}
		return koogAgent
	}

	private fun planWith(
		koogAgent: KoogDispatchAgent,
		agentFactory: KoogAgentFactory? = null
	): KoogAgentPlanAdapter {
		val planAdapter =
			if (agentFactory == null) {
				adapter(
					koogAgent,
					Duration.ofMillis(DEADLINE_MS),
					circuitBreaker = circuitBreaker,
					emergencyQueue = queue
				)
			} else {
				adapter(
					koogAgent,
					Duration.ofMillis(DEADLINE_MS),
					circuitBreaker = circuitBreaker,
					emergencyQueue = queue,
					agentFactory = agentFactory
				)
			}
		planAdapter.addTickListener {
			ticks += it
			recorder.onTick(it)
		}
		return planAdapter
	}

	private fun plan(planAdapter: KoogAgentPlanAdapter) = runBlocking { planAdapter.plan(observation) }

	@Test
	fun `pins 1 to 4 - a timed-out cycle that posted is TIMEOUT_WITH_EMERGENCY, runs no fallback and commits under LLM`() {
		val planAdapter = planWith(agent { poster.post(llmCancel) })

		val decisions = plan(planAdapter)

		// 1. the outcome, and nothing of a fallback or a no-op
		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_WITH_EMERGENCY)
		assertThat(ticks.single().timeoutNoOpCause).isEqualTo(null)
		// 2. no fallback
		assertThat(decisions).isEmpty()
		// 3. the commit at the first drain after the post, author LLM, D - P <= 1
		published = 8L
		val commits =
			LowLevelDrain(
				LowLevelCommandQueue(),
				{ _, _, _ -> CommitResult.Done },
				emergency =
					EmergencyChannel(queue) { _, _ ->
						CommitResult.Done
					}
			).drainAt(8L)
		val commit = commits.single()
		assertThat(commit.command.author).isEqualTo(ActionAuthor.LLM)
		assertThat(commit.emergencyPostedTick).isEqualTo(7L)
		assertThat(commit.drainTick - checkNotNull(commit.emergencyPostedTick)).isLessThanOrEqualTo(1L)
		val snapshot = recorder.snapshot()
		assertThat(snapshot.ticksByOutcome[TickOutcome.TIMEOUT_WITH_EMERGENCY.name]).isEqualTo(1L)
		assertThat(snapshot.actionsByAuthor[ActionAuthor.RULE_FALLBACK.name]).isEqualTo(0L)
		// 4. a timeout is still a failure of the LLM
		assertThat(circuitBreaker.consecutiveFailures).isEqualTo(1)
	}

	@Test
	fun `pin 5 - the same cycle without a post is a silent deadline miss (no fallback since 1413)`() {
		plan(planWith(agent {}))

		assertThat(ticks.map { it.outcome to it.timeoutNoOpCause })
			.containsExactly(TickOutcome.TIMEOUT_NOOP to TimeoutNoOpCause.DEADLINE_MISS)
	}

	@Test
	fun `pin 6 - a cut cycle that posted is TIMEOUT_WITH_EMERGENCY with generationCut and no fallback`() {
		plan(
			planWith(
				agent(timesOut = false) {
					poster.post(llmCancel)
					checkNotNull(coroutineContext[OllamaCycleReplies]).record(doneReason = "length", evalCount = 1)
				}
			)
		)

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_WITH_EMERGENCY)
		assertThat(ticks.single().generationCut).isEqualTo(true)
	}

	@Test
	fun `pin 7 - a cycle that posted and then threw runs no fallback and no retry, and is LLM_ACTIONS`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		var calls = 0
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			calls++
			poster.post(llmCancel)
			throw IllegalStateException("tool failure after the post")
		}

		plan(planWith(koogAgent))

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.LLM_ACTIONS)
		assertThat(calls, name = "no retry after the post").isEqualTo(1)
	}

	@Test
	fun `pin 8 - the counter is the cycle's own - drifted counters, a system post and a post of the cycle before`() {
		// A preceding agent-creation failure hands no batch over through the correlation counter (the counters drift).
		val koogAgent = agent { poster.post(llmCancel) }
		val factory = mockk<KoogAgentFactory>()
		coEvery { factory.createAgent(any()) } throws IllegalStateException("cold model") andThen koogAgent
		val planAdapter = planWith(koogAgent, factory)

		plan(planAdapter)
		plan(planAdapter)

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.LLM_EXCEPTION, TickOutcome.TIMEOUT_WITH_EMERGENCY)
	}

	@Test
	fun `pin 8 - an EMERGENCY_SYSTEM post during the cycle and a post of the cycle before do not count`() {
		var post: suspend () -> Unit = { poster.post(llmCancel) }
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			post()
			delay(DEADLINE_EXCEEDED_MS)
			emptyList()
		}
		val planAdapter = planWith(koogAgent)

		plan(planAdapter)
		post = { poster.post(LowLevelCommand.EmergencyHold("Train #1", ActionAuthor.EMERGENCY_SYSTEM, 0L)) }
		plan(planAdapter)

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_WITH_EMERGENCY, TickOutcome.TIMEOUT_NOOP)
	}

	@Test
	fun `pin 9 - a post the MANUAL gate dropped before the queue does not count`() {
		modeState.setOverride(DispatcherMode.MANUAL)

		plan(planWith(agent { poster.post(llmCancel) }))

		assertThat(queue.pendingPosts(), name = "nothing reached the queue").isEqualTo(0)
		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_NOOP)
	}

	@Test
	fun `pin 9 - a post the queue accepted and the drain refuses still counts`() {
		plan(planWith(agent { poster.post(LowLevelCommand.EmergencyCancel("R99", ActionAuthor.LLM, 0L)) }))

		val refused =
			LowLevelDrain(
				LowLevelCommandQueue(),
				{ _, _, _ -> CommitResult.Done },
				emergency =
					EmergencyChannel(queue) { _, _ ->
						CommitResult.Refused(Denial.Plain(DenialCode.DROPPED_INVALID, "Route R99 is not live; nothing changed"))
					}
			).drainAt(8L)

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_WITH_EMERGENCY)
		assertThat((refused.single().result as CommitResult.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
	}

	@Test
	fun `pin 10 - cancel_route with emergency from the V2 tool posts at once and commits after its cycle timed out`() {
		// Issue #1639: the real tool is the producer now; the snapshot shows R1, entered by its train.
		val snapshot =
			DispatchLoopSnapshot.EMPTY.copy(
				tick = published,
				snapshot =
					SimulationSnapshot.EMPTY.copy(
						routes = listOf(RouteReading("R1", "Train #2", "S1", "S2", listOf("s1"), entered = true))
					)
			)
		val tool = CancelRouteByIdTool(SinkHolder(), V2ToolInputs(RouteTable.EMPTY, { snapshot }) { poster })
		var result: ToolResult? = null
		val planAdapter = planWith(agent { result = tool.execute(mapOf("route" to "R1", "emergency" to true)) })

		plan(planAdapter)

		assertThat(result).isEqualTo(ToolResult.Success(EMERGENCY_ENTERED))
		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_WITH_EMERGENCY)
		published = 8L
		val commit =
			LowLevelDrain(
				LowLevelCommandQueue(),
				{ _, _, _ -> CommitResult.Done },
				emergency = EmergencyChannel(queue) { _, _ -> CommitResult.Done }
			).drainAt(8L).single()
		assertThat(commit.command).isEqualTo(llmCancel)
		// The figures of #1484: P = 7, D = 8 (D - P <= 1), N = 7 (D - N = 1).
		assertThat(commit.emergencyPostedTick).isEqualTo(7L)
		assertThat(commit.snapshotTick).isEqualTo(7L)
		assertThat(commit.drainTick - commit.snapshotTick).isLessThanOrEqualTo(1L)
	}

	@Test
	fun `pin 11 - a cycle whose only call is an emergency cancel is LLM_ACTIONS with a history line`() {
		// KTL B2: the success path counted such a cycle as silent, and the history showed no call of it.
		val snapshot =
			DispatchLoopSnapshot.EMPTY.copy(
				tick = published,
				snapshot =
					SimulationSnapshot.EMPTY.copy(
						routes = listOf(RouteReading("R1", "Train #2", "S1", "S2", listOf("s1"), entered = false))
					)
			)
		val sinkHolder = SinkHolder()
		val history = CycleHistory(capacity = 3)
		val tool = CancelRouteByIdTool(sinkHolder, V2ToolInputs(RouteTable.EMPTY, { snapshot }) { poster })
		val planAdapter =
			adapter(
				agent(timesOut = false) { tool.execute(mapOf("route" to "R1", "emergency" to true)) },
				Duration.ofSeconds(5),
				sinkHolder = sinkHolder,
				cycleHistory = history,
				circuitBreaker = circuitBreaker,
				emergencyQueue = queue
			)
		planAdapter.addTickListener { ticks += it }

		plan(planAdapter)

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.LLM_ACTIONS)
		assertThat(history.snapshot().single().calls).containsExactly("cancel_route(R1, emergency)")
	}

	@Test
	fun `pin 12 - a cycle with an emergency cancel and a no_op is LLM_ACTIONS`() {
		// Review of #1639 row b: the no_op made the cycle silent although its emergency post acted.
		val snapshot =
			DispatchLoopSnapshot.EMPTY.copy(
				tick = published,
				snapshot =
					SimulationSnapshot.EMPTY.copy(
						routes = listOf(RouteReading("R1", "Train #2", "S1", "S2", listOf("s1"), entered = false))
					)
			)
		val sinkHolder = SinkHolder()
		val cancel = CancelRouteByIdTool(sinkHolder, V2ToolInputs(RouteTable.EMPTY, { snapshot }) { poster })
		val noOp = V2NoOpTool(sinkHolder)
		val planAdapter =
			adapter(
				agent(timesOut = false) {
					cancel.execute(mapOf("route" to "R1", "emergency" to true))
					noOp.execute(mapOf("reason" to "nothing else to do"))
				},
				Duration.ofSeconds(5),
				sinkHolder = sinkHolder,
				cycleHistory = CycleHistory(capacity = 3),
				circuitBreaker = circuitBreaker,
				emergencyQueue = queue
			)
		planAdapter.addTickListener { ticks += it }

		plan(planAdapter)

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.LLM_ACTIONS)
	}

	private companion object {
		const val DEADLINE_MS = 100L
		const val DEADLINE_EXCEEDED_MS = 2_000L
	}
}
