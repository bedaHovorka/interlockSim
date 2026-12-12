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
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaCycleReplies
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.coroutines.coroutineContext

/**
 * `EmergencyPostedBeforeTimeoutCommitsTest` (traffic-simulation-expert ruling on `TIMEOUT_WITH_EMERGENCY`, option
 * (b), pins 1-9; Issue #1484): a cycle whose tool posted an emergency command and that then hit its deadline is
 * [TickOutcome.TIMEOUT_WITH_EMERGENCY]; no rule fallback runs, and the emergency command commits at its D with author
 * `LLM`. The fake [KoogDispatchAgent] posts through the real [EmergencyPoster] to a real [EmergencyCommandQueue] inside
 * `decideAsync` and then suspends past the inference timeout (the real `withTimeout`). No V1 tool can post (SP11, R34),
 * so the fake agent is the honest producer.
 */
class EmergencyPostedBeforeTimeoutCommitsTest {
	/** The published tick the queue stamps P from. */
	@Volatile
	private var published = 7L

	private val queue = EmergencyCommandQueue { published }
	private val modeState = DispatcherModeState()
	private val poster = EmergencyPoster(queue, modeState)
	private val fallback =
		mockk<Dispatcher>().also { every { it.decide(any()) } returns listOf(DispatchDecision.NoAction) }
	private val circuitBreaker = LlmCircuitBreaker()
	private val ticks = mutableListOf<TickRecord>()
	private val recorder =
		DefaultDispatcherRunRecorder(
			runId = "emergency-timeout",
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params = RunParameters(0L, 0, 0.28, 3, "qwen2.5:7b-instruct", null)
		)

	/** A queued train: the station is not idle, so a silent ending would consult the fallback. */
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
					fallback,
					Duration.ofMillis(DEADLINE_MS),
					circuitBreaker = circuitBreaker,
					emergencyQueue = queue
				)
			} else {
				adapter(
					koogAgent,
					fallback,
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
		verify(exactly = 0) { fallback.decide(any()) }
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
	fun `pin 5 - the same cycle without a post falls back as today`() {
		plan(planWith(agent {}))

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.RULE_FALLBACK)
		verify(exactly = 1) { fallback.decide(any()) }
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
		verify(exactly = 0) { fallback.decide(any()) }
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
		verify(exactly = 0) { fallback.decide(any()) }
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

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.RULE_FALLBACK, TickOutcome.TIMEOUT_WITH_EMERGENCY)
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

		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.TIMEOUT_WITH_EMERGENCY, TickOutcome.RULE_FALLBACK)
	}

	@Test
	fun `pin 9 - a post the MANUAL gate dropped before the queue does not count`() {
		modeState.setOverride(DispatcherMode.MANUAL)

		plan(planWith(agent { poster.post(llmCancel) }))

		assertThat(queue.pendingPosts(), name = "nothing reached the queue").isEqualTo(0)
		assertThat(ticks.map { it.outcome }).containsExactly(TickOutcome.RULE_FALLBACK)
		verify(exactly = 1) { fallback.decide(any()) }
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
		verify(exactly = 0) { fallback.decide(any()) }
	}

	private companion object {
		const val DEADLINE_MS = 100L
		const val DEADLINE_EXCEEDED_MS = 2_000L
	}
}
