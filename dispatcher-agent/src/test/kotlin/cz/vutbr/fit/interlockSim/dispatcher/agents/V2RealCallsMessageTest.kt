/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.endsWith
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import org.junit.jupiter.api.Test

/**
 * The cycle message of [PromptVariant.V2_REAL_CALLS] (Issue #1804): the V2 message with three edits.
 */
class V2RealCallsMessageTest {
	private companion object {
		const val REAL_CALLS_LINE =
			"A tool call written in the reply text does nothing. Make every call as a real tool call."
		const val V2_REMINDER =
			"Reminder: a granted route reservation alone does not move a train — call " +
				"approve_train(trainId) for each queued train above once you want it to depart."
		const val REAL_CALLS_REMINDER =
			"Reminder: a granted route reservation alone does not move a train — use the " +
				"approve_train tool for each queued train above once you want it to depart."
		const val SKIPPED_HEADER = "=== TRAINS WITH NO ACCEPTED ROUTE REQUEST IN THE PREVIOUS CYCLE ==="
		const val MOVING = "Train #1"
		const val WAITING = "Train #2"
	}

	private val observation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					trainPositions =
						listOf(MOVING, WAITING).map { TrainPositionReading(it, 0.0, 0.0, 0.0, null) },
					trainPerceptions = listOf(perception(MOVING, 10.0), perception(WAITING, 0.0))
				),
			unapprovedTrains = listOf(QueuedTrainObservation("Train #3", "B", "A"))
		)

	private fun perception(
		train: String,
		velocity: Double
	) = TrainPerceptionReading(
		trainId = train,
		signalAheadName = "S1",
		signalAheadAspect = null,
		distanceToSignalAheadMetres = 0.0,
		currentSpeedLimitMps = 20.0,
		velocity = velocity,
		acceleration = 0.0,
		totalDistance = 0.0,
		frontSectionName = null,
		destinationInOutName = "B",
		scheduledArrivalTime = 100.0,
		isDwelling = false
	)

	private fun historyWithSkippedTrains(capacity: Int = 0) =
		CycleHistory(capacity).also {
			it.skippedTrainsNote.recordCycle(skippedTrainIds = setOf(MOVING, WAITING), silent = true)
		}

	private fun render(
		asksForRealToolCalls: Boolean,
		observation: DispatchObservation = this.observation,
		stationCapacity: Int = 4,
		history: CycleHistory = historyWithSkippedTrains(),
		outcomes: List<AppliedOutcome> = emptyList()
	): String {
		val channel = AppliedOutcomeChannel()
		outcomes.forEach(channel::publish)
		return CycleMessageRenderer(
			cycleHistory = history,
			outcomeFeed = channel,
			stationCapacity = stationCapacity,
			toolSurface = ToolSurface.V2,
			asksForRealToolCalls = asksForRealToolCalls
		).render(observation, null)
	}

	private val v2 = render(asksForRealToolCalls = false)
	private val realCalls = render(asksForRealToolCalls = true)

	@Test
	fun `the line about written tool calls is the last line, after the closing line`() {
		assertThat(realCalls).endsWith("${CycleMessageRenderer.TOOL_CALLING_CLOSING_LINE}\n$REAL_CALLS_LINE\n")
		assertThat(v2).doesNotContain(REAL_CALLS_LINE)
	}

	@Test
	fun `there is no block of trains with no accepted route request`() {
		assertThat(v2).contains(SKIPPED_HEADER)
		assertThat(realCalls).doesNotContain("NO ACCEPTED ROUTE REQUEST")
		assertThat(realCalls).doesNotContain("Cycles in a row without any command")
	}

	@Test
	fun `the reminder names the approve_train tool without the call notation`() {
		assertThat(v2).contains(V2_REMINDER)
		assertThat(realCalls).contains(REAL_CALLS_REMINDER)
		assertThat(realCalls).doesNotContain("approve_train(")
	}

	@Test
	fun `the message is the V2 message with exactly these three edits`() {
		val skippedBlock = historyWithSkippedTrains().skippedTrainsNote.renderPromptBlock()
		assertThat(v2).contains(skippedBlock)
		assertThat(v2).contains(V2_REMINDER)

		val expected = v2.replace(skippedBlock, "").replace(V2_REMINDER, REAL_CALLS_REMINDER) + "$REAL_CALLS_LINE\n"

		assertThat(realCalls).isEqualTo(expected)
		assertThat(realCalls.lines().filter { "call approve_train(trainId)" in it }).isEmpty()
	}

	@Test
	fun `with the station full there is no reminder and the line is still last`() {
		val message = render(asksForRealToolCalls = true, stationCapacity = 2)

		assertThat(message).doesNotContain("Reminder:")
		assertThat(message).endsWith("$REAL_CALLS_LINE\n")
	}

	@Test
	fun `with no queued train there is no reminder and the line is still last`() {
		val message = render(asksForRealToolCalls = true, observation = observation.copy(unapprovedTrains = emptyList()))

		assertThat(message).doesNotContain("Reminder:")
		assertThat(message).endsWith("$REAL_CALLS_LINE\n")
	}

	@Test
	fun `history and outcome lines stay as on V2`() {
		fun history() = historyWithSkippedTrains(capacity = 3).apply { record(5.0, TickOutcome.LLM_ACTIONS, emptyList()) }
		val outcomes = listOf(AppliedOutcome.Approved("Train #1", admitted = true, id = CommandId(1L), tickIndex = 1L))
		val v2 = render(asksForRealToolCalls = false, history = history(), outcomes = outcomes)
		val skippedBlock = history().skippedTrainsNote.renderPromptBlock()
		assertThat(v2).contains(history().renderPromptBlock(PromptBudget(ToolSurface.V2), null))
		assertThat(v2).contains("Train #1")

		val expected = v2.replace(skippedBlock, "").replace(V2_REMINDER, REAL_CALLS_REMINDER) + "$REAL_CALLS_LINE\n"

		assertThat(render(asksForRealToolCalls = true, history = history(), outcomes = outcomes)).isEqualTo(expected)
	}

	@Test
	fun `a V1 renderer refuses the flag`() {
		assertFailure { CycleMessageRenderer(toolSurface = ToolSurface.V1, asksForRealToolCalls = true) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `each skipped train still in the area has its own line`() {
		val lines = realCalls.lines()
		listOf(MOVING, WAITING).forEach { train ->
			assertThat(lines.count { it.startsWith("- $train (active) -> ") }, name = train).isEqualTo(1)
		}
		assertThat(lines.single { it.startsWith("- $WAITING ") }).contains("standing at signal \"S1\" (STOP)")
		assertThat(lines.single { it.startsWith("- $MOVING ") }).doesNotContain("standing at signal")
	}
}
