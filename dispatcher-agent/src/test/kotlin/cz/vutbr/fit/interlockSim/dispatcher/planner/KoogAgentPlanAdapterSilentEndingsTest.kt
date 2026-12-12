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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Issue #1413: every cycle ending without a command is silent — nothing acts, the command queue stays empty, the tick
 * carries its own silent-cycle cause, and the next cycle message names the trains whose NEXT SECTION was offered and got
 * no command. Until #1413 these endings ran the rule fallback, which decided on the latest published state (Issue #1343,
 * which this file pinned before it was converted).
 *
 * The scenario: `Train #4` approaches `zB` on `kB` with no path set up, so the cycle message offers `zB → doA1`.
 */
@DisplayName("KoogAgentPlanAdapter: silent endings act on nothing and feed the skipped-trains note (#1413)")
class KoogAgentPlanAdapterSilentEndingsTest {
	private companion object {
		const val TRAIN = "Train #4"
		const val CYCLE_SIM_TIME = 100.0
	}

	private val trainOnKb =
		BlockInputObservation(
			blockId = "kB",
			towardSemaphoreName = "zB",
			state = TrackFacility.State.OCCUPIED,
			ownerTrainId = TRAIN,
			isApproachingThisInput = true,
			pathSetUpTowardThisInput = false,
			pathAlreadyExtendedBeyond = false,
			candidateTargets = semaphoreCandidates("doA1")
		)

	private fun observationAt(simTime: Double = CYCLE_SIM_TIME): DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					simTime = simTime,
					trainPositions = listOf(trainPosition(TRAIN, velocity = 5.0))
				),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = listOf(trainOnKb)
		)

	private class Run(
		val planAdapter: KoogAgentPlanAdapter,
		val commandQueue: ActuatorCommandQueue,
		val history: CycleHistory
	) {
		val recorded = mutableListOf<TickRecord>()

		init {
			planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })
		}
	}

	private fun run(
		koogAgent: KoogDispatchAgent = mockk(),
		inferenceTimeout: Duration = Duration.ofSeconds(30),
		sinkHolder: SinkHolder = SinkHolder(),
		circuitBreaker: LlmCircuitBreaker = LlmCircuitBreaker(),
		agentFactory: KoogAgentFactory =
			mockk<KoogAgentFactory>().also { coEvery { it.createAgent(any()) } returns koogAgent }
	): Run {
		val commandQueue = ActuatorCommandQueue()
		val history = CycleHistory(capacity = 0)
		return Run(
			adapter(
				koogAgent,
				inferenceTimeout,
				commandQueue = commandQueue,
				sinkHolder = sinkHolder,
				cycleHistory = history,
				circuitBreaker = circuitBreaker,
				agentFactory = agentFactory
			),
			commandQueue,
			history
		)
	}

	private fun silentAgent(): KoogDispatchAgent =
		mockk<KoogDispatchAgent>().also { coEvery { it.decideAsync(any()) } returns emptyList() }

	private fun timingOutAgent(): KoogDispatchAgent =
		mockk<KoogDispatchAgent>().also {
			coEvery { it.decideAsync(any()) } coAnswers {
				delay(500)
				emptyList()
			}
		}

	private fun throwingAgent(): KoogDispatchAgent =
		mockk<KoogDispatchAgent>().also { coEvery { it.decideAsync(any()) } throws IllegalStateException("boom") }

	private fun Run.planOnce(observation: DispatchObservation = observationAt()) =
		runBlocking { planAdapter.plan(observation) }

	private fun assertActedOnNothing(
		run: Run,
		decisions: List<*>
	) {
		assertThat(decisions, name = "returned decisions").isEmpty()
		assertThat(run.commandQueue.drain(), name = "posted decisions").isEmpty()
	}

	@Test
	@DisplayName("an empty plan acts on nothing, is TIMEOUT_NOOP with EMPTY_UNPARSEABLE and names the skipped train")
	fun emptyPlan() {
		val run = run(silentAgent())

		assertActedOnNothing(run, run.planOnce())

		val record = run.recorded.single()
		assertThat(record.outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(record.timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.EMPTY_UNPARSEABLE)
		assertThat(record.nextSectionOffers?.skippedTrainIds).isEqualTo(setOf(TRAIN))
		assertThat(run.history.skippedTrainsNote.renderPromptBlock())
			.contains("- $TRAIN\nCycles in a row without any command: 1\n")
	}

	@Test
	@DisplayName("a timeout acts on nothing, is TIMEOUT_NOOP with DEADLINE_MISS and names the skipped train")
	fun timeout() {
		val run = run(timingOutAgent(), inferenceTimeout = Duration.ofMillis(50))

		assertActedOnNothing(run, run.planOnce())

		val record = run.recorded.single()
		assertThat(record.outcome).isEqualTo(TickOutcome.TIMEOUT_NOOP)
		assertThat(record.timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.DEADLINE_MISS)
		assertThat(record.nextSectionOffers?.skippedTrainIds).isEqualTo(setOf(TRAIN))
		assertThat(run.history.skippedTrainsNote.renderPromptBlock()).contains("- $TRAIN\n")
	}

	@Test
	@DisplayName("an exception acts on nothing, is LLM_EXCEPTION and names the skipped train")
	fun exception() {
		val run = run(throwingAgent())

		assertActedOnNothing(run, run.planOnce())

		val record = run.recorded.single()
		assertThat(record.outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
		assertThat(record.timeoutNoOpCause).isNull()
		assertThat(record.nextSectionOffers?.skippedTrainIds).isEqualTo(setOf(TRAIN))
	}

	@Test
	@DisplayName("an agent-creation failure acts on nothing, is LLM_EXCEPTION, counts no offer and feeds no breaker")
	fun agentCreationFailure() {
		val agentFactory =
			mockk<KoogAgentFactory>().also { coEvery { it.createAgent(any()) } throws IllegalStateException("unreachable") }
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		val run = run(agentFactory = agentFactory, circuitBreaker = breaker)

		assertActedOnNothing(run, run.planOnce())

		val record = run.recorded.single()
		assertThat(record.outcome).isEqualTo(TickOutcome.LLM_EXCEPTION)
		assertThat(record.nextSectionOffers, name = "no cycle message was shown").isNull()
		// Ruling on #1413, decision 5: a creation failure does not feed the breaker (out of scope).
		assertThat(breaker.consecutiveFailures).isEqualTo(0)
		// No message, so no train is named; the silence is still counted for a later note.
		assertThat(run.history.skippedTrainsNote.renderPromptBlock()).isEmpty()
	}

	@Test
	@DisplayName("an open breaker acts on nothing, is TIMEOUT_NOOP with CIRCUIT_OPEN, keeps the last trains")
	fun breakerOpen() {
		val breaker = LlmCircuitBreaker(failureThreshold = 1, cooldownSeconds = 60.0)
		val run = run(throwingAgent(), circuitBreaker = breaker)

		// Cycle 1 throws twice (attempt and retry): one cycle-level failure opens the breaker.
		run.planOnce(observationAt(0.0))
		// Cycle 2 is skipped: no LLM call, no message, nothing acts.
		val decisions = run.planOnce(observationAt(1.0))

		assertActedOnNothing(run, decisions)
		assertThat(run.recorded.map { it.outcome })
			.containsExactly(TickOutcome.LLM_EXCEPTION, TickOutcome.TIMEOUT_NOOP)
		val skip = run.recorded.last()
		assertThat(skip.timeoutNoOpCause).isEqualTo(TimeoutNoOpCause.CIRCUIT_OPEN)
		assertThat(skip.latencyMs).isNull()
		assertThat(skip.nextSectionOffers).isNull()
		assertThat(run.history.skippedTrainsNote.renderPromptBlock())
			.contains("- $TRAIN\nCycles in a row without any command: 2\n")
	}

	@Test
	@DisplayName("a cycle that requests the offered route acts, names no train and resets the silent count")
	fun actingCycleResetsTheNote() {
		val sinkHolder = SinkHolder()
		var acting = false
		val agent =
			mockk<KoogDispatchAgent>().also {
				coEvery { it.decideAsync(any()) } coAnswers {
					if (acting) sinkHolder.emit(DispatchAction.RequestRoute(TRAIN, "zB", "doA1"))
					emptyList()
				}
			}
		val run = run(agent, sinkHolder = sinkHolder)

		run.planOnce(observationAt(0.0))
		assertThat(run.history.skippedTrainsNote.renderPromptBlock()).contains("- $TRAIN\n")
		acting = true
		run.planOnce(observationAt(1.0))

		assertThat(run.recorded.last().outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
		assertThat(run.history.skippedTrainsNote.renderPromptBlock()).isEmpty()
	}
}
