/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import ai.koog.agents.core.agent.AIAgent
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test

/**
 * A dynamic prompt part over its budget is cut by a written rule (Issue #1637, SP11.6; agent-architect, decided):
 * the list is cut from its end, the kept lines end with one line that says what was left out, and the cut is
 * recorded on the cycle's [CyclePromptCuts] for the run JSON. A list within its budget renders byte for byte as
 * before.
 */
class PromptPartCutTest {
	private fun observation(
		active: Int,
		queued: Int
	): DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					trainPositions =
						(1..active).map {
							TrainPositionReading(
								trainId = "Train #$it",
								velocity = 5.0,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null
							)
						}
				),
			unapprovedTrains =
				(1..queued).map {
					QueuedTrainObservation(trainId = "Queued #$it", destinationInOutName = "A", entryInOutName = "B")
				},
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	/** Renders one cycle message under [budget] and a fresh [CyclePromptCuts]. */
	private fun render(
		budget: PromptBudget,
		observation: DispatchObservation,
		outcomes: List<AppliedOutcome> = emptyList(),
		history: CycleHistory = CycleHistory(capacity = 0)
	): Pair<String, CyclePromptCuts> {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val channel = AppliedOutcomeChannel()
		outcomes.forEach(channel::publish)
		val agent =
			KoogDispatchAgentImpl(
				aiAgent,
				history,
				outcomeFeed = channel,
				toolSurface = budget.surface,
				promptBudget = budget
			)
		val cuts = CyclePromptCuts()
		runBlocking { withContext(cuts) { agent.decideAsync(observation) } }
		return prompts.single() to cuts
	}

	private fun blocked(index: Int): AppliedOutcome =
		AppliedOutcome.Blocked(
			trainId = "Train #$index",
			fromEndpointName = "S$index",
			toEndpointName = "A",
			attemptedPaths = 2,
			id = CommandId(index.toLong()),
			tickIndex = 1L
		)

	@Test
	fun `a train list within its budget is rendered whole and records no cut`() {
		val (prompt, cuts) = render(PromptBudget(ToolSurface.V2), observation(active = 24, queued = 3))

		assertThat(prompt).contains("- Train #24 (active)")
		assertThat(prompt).contains("- Queued #3 (queued)")
		assertThat(prompt).doesNotContain("not shown")
		assertThat(cuts.cutParts).isEmpty()
	}

	@Test
	fun `a train list over its budget is cut from its end and ends with the left-out line`() {
		// A factor this high leaves room for a few train lines only.
		val budget = PromptBudget(ToolSurface.V2, tokenFactor = 60.0)

		val (prompt, cuts) = render(budget, observation(active = 6, queued = 2))

		val trainLines = prompt.lines().filter { it.startsWith("- Train #") || it.startsWith("- Queued #") }
		val leftOut = 8 - trainLines.size
		assertThat(prompt).contains("… $leftOut more trains not shown")
		assertThat(trainLines.map { it.substringBefore(" (") }).isEqualTo((1..trainLines.size).map { "- Train #$it" })
		assertThat(prompt).doesNotContain("- Train #6 (active)")
		assertThat(cuts.cutParts).isEqualTo(setOf(PromptPart.TRAINS))
		assertThat(cuts.hiddenActiveTrainIds).isEqualTo((trainLines.size + 1..6).map { "Train #$it" }.toSet())
	}

	@Test
	fun `after a train cut the name rule says the lists are cut, and without a cut it says they are complete`() {
		val (cutPrompt, _) = render(PromptBudget(ToolSurface.V2, tokenFactor = 60.0), observation(active = 6, queued = 2))
		val (wholePrompt, _) = render(PromptBudget(ToolSurface.V2), observation(active = 6, queued = 2))

		assertThat(cutPrompt).doesNotContain("complete set of trains")
		assertThat(cutPrompt).contains(
			"The two lists above are cut to fit the prompt; a train not shown may not be named this cycle. Pass a " +
				"trainId/trainName exactly as written there, never one you inferred."
		)
		assertThat(wholePrompt).contains(
			"The two lists above are the complete set of trains you may name this cycle; pass a trainId/trainName " +
				"exactly as written there, never one you inferred."
		)
	}

	@Test
	fun `outcome lines over their budget are cut from their end and end with the left-out line`() {
		val budget = PromptBudget(ToolSurface.V1, tokenFactor = 30.0)

		val (prompt, cuts) = render(budget, observation(active = 0, queued = 0), (1..9).map(::blocked))

		val outcomeLines = prompt.lines().filter { it.startsWith("- request_route") }
		assertThat(outcomeLines.size < 9, name = "some outcome lines are left out").isTrue()
		assertThat(prompt).contains("… ${9 - outcomeLines.size} more outcome lines not shown")
		assertThat(cuts.cutParts).isEqualTo(setOf(PromptPart.OUTCOME_LINES))
	}

	@Test
	fun `a history over its budget keeps the newest cycles after one omission line`() {
		val history = CycleHistory(capacity = 20)
		(1..20).forEach { history.record(it.toDouble(), TickOutcome.LLM_NO_OP, emptyList()) }
		// A factor of 3 leaves room for some of the 20 history lines only.
		val budget = PromptBudget(ToolSurface.V1, tokenFactor = 3.0)

		val (prompt, cuts) = render(budget, observation(active = 0, queued = 0), history = history)

		val lines = prompt.lines()
		val historyLines = lines.filter { it.startsWith("t=") }
		val leftOut = 20 - historyLines.size
		assertThat(leftOut > 0, name = "some history lines are left out").isTrue()
		assertThat(historyLines.map { it.substringBefore(" ") }).isEqualTo((leftOut + 1..20).map { "t=$it.0" })
		val header = lines.indexOfFirst { it.startsWith("=== YOUR LAST") }
		assertThat(lines[header + 1]).isEqualTo("… $leftOut older cycles not shown")
		assertThat(cuts.cutParts).isEqualTo(setOf(PromptPart.CYCLE_HISTORY))
	}

	@Test
	fun `a history within its budget is rendered whole and records no cut`() {
		val history = CycleHistory(capacity = 3)
		(1..3).forEach { history.record(it.toDouble(), TickOutcome.LLM_NO_OP, emptyList()) }

		val (prompt, cuts) = render(PromptBudget(ToolSurface.V1), observation(active = 1, queued = 0), history = history)

		assertThat(prompt).isEqualTo(
			history.renderPromptBlock() + render(PromptBudget(ToolSurface.V1), observation(active = 1, queued = 0)).first
		)
		assertThat(cuts.cutParts).isEmpty()
	}

	@Test
	fun `a cycle message rendered outside a cycle context records nothing and still cuts`() {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val agent =
			KoogDispatchAgentImpl(aiAgent, toolSurface = ToolSurface.V2, promptBudget = PromptBudget(ToolSurface.V2, 60.0))

		runBlocking { agent.decideAsync(observation(active = 6, queued = 0)) }

		assertThat(prompts.single()).contains("more trains not shown")
		assertThat(
			prompts
				.single()
				.trimEnd()
				.lines()
				.last()
		).isEqualTo(
			"When your actions for this tick are done, finish with one short plain-text sentence and no further tool calls."
		)
	}
}
