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
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.agents.CyclePromptCuts
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptPart
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

/**
 * The cut of a dynamic prompt part is counted in the run JSON (Issue #1637, SP11.6): the adapter installs a fresh
 * [CyclePromptCuts] around each cycle, hands its cut parts to the tick, and the recorder counts the cycles per cut
 * part (`promptPartCuts`). A train the cut left out of the message was offered no NEXT SECTION.
 */
class PromptPartCutRecordTest {
	private fun recorder(arm: DispatcherArm) =
		DefaultDispatcherRunRecorder(
			runId = "prompt-cuts-1637",
			arm = arm,
			params = RunParameters(0L, 0, 0.0, 3, "m", null)
		)

	/** Two active trains, each offered one NEXT SECTION hop. */
	private val observation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					simTime = 5.0,
					trainPositions = listOf(trainPosition("Train #1", 5.0), trainPosition("Train #2", 5.0))
				),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs =
				listOf("Train #1" to "zA", "Train #2" to "zB").mapIndexed { index, (train, origin) ->
					BlockInputObservation(
						blockId = "k$index",
						towardSemaphoreName = origin,
						state = TrackFacility.State.OCCUPIED,
						ownerTrainId = train,
						isApproachingThisInput = true,
						pathSetUpTowardThisInput = false,
						pathAlreadyExtendedBeyond = false,
						candidateTargets = semaphoreCandidates("target$index")
					)
				}
		)

	@Test
	fun `the cut parts of a cycle reach its tick, and a hidden train is offered nothing`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } coAnswers {
			currentCoroutineContext()[CyclePromptCuts]?.record(PromptPart.TRAINS, listOf("Train #2"))
			emptyList()
		}
		val ticks = mutableListOf<TickRecord>()
		val adapter = adapter(koogAgent)
		adapter.addTickListener { ticks.add(it) }

		runBlocking { adapter.plan(observation) }

		assertThat(ticks.single().promptCuts).isEqualTo(setOf(PromptPart.TRAINS))
		assertThat(ticks.single().nextSectionOffers?.offered).isEqualTo(1)
		assertThat(ticks.single().nextSectionOffers?.skippedTrainIds).isEqualTo(setOf("Train #1"))
	}

	@Test
	fun `a cycle without a cut offers every train and records no cut part`() {
		val koogAgent = mockk<KoogDispatchAgent>()
		coEvery { koogAgent.decideAsync(any()) } returns emptyList()
		val ticks = mutableListOf<TickRecord>()
		val adapter = adapter(koogAgent)
		adapter.addTickListener { ticks.add(it) }

		runBlocking { adapter.plan(observation) }

		assertThat(ticks.single().promptCuts).isEqualTo(emptySet())
		assertThat(ticks.single().nextSectionOffers?.offered).isEqualTo(2)
	}

	@Test
	fun `the run JSON counts the cycles per cut part for an LLM arm and has none for a rule-based one`() {
		val llm = recorder(DispatcherArm.LLM_TOOL_CALLING)
		llm.onTick(TickRecord(TickOutcome.LLM_NO_OP, 1.0, promptCuts = setOf(PromptPart.TRAINS)))
		llm.onTick(TickRecord(TickOutcome.LLM_NO_OP, 2.0, promptCuts = setOf(PromptPart.TRAINS, PromptPart.OUTCOME_LINES)))
		llm.onTick(TickRecord(TickOutcome.LLM_NO_OP, 3.0))

		val snapshot = llm.snapshot()

		assertThat(snapshot.promptPartCuts).isEqualTo(
			mapOf("CYCLE_HISTORY" to 0L, "OUTCOME_LINES" to 1L, "TRAINS" to 2L, "YOUR_ROUTES" to 0L)
		)
		assertThat(recorder(DispatcherArm.RULE_BASED).snapshot().promptPartCuts).isEqualTo(null)
		val json = Json { encodeDefaults = true }
		assertThat(json.decodeFromString(DispatcherRunSnapshot.serializer(), json.encodeToString(snapshot)).promptPartCuts)
			.isEqualTo(snapshot.promptPartCuts)
	}
}
