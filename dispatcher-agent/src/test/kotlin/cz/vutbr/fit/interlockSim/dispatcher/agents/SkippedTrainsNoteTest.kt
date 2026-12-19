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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.NextSectionOfferCount
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerTickListener
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.adapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.trainPosition
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord as PlannerTickRecord

/**
 * The skipped-trains note of the next cycle message (Issue #1413, agent-architect 2026-12-08): it names only the trains
 * whose NEXT SECTION was offered and that got no command, at most five lines then "and n more", and it states a fact
 * and a count of silent cycles, never a cause and never the idle bound. Trains are sorted by id so a replay renders
 * the same text (traffic-simulation-expert ruling).
 */
class SkippedTrainsNoteTest {
	@Test
	fun `a fresh note renders nothing`() {
		assertThat(SkippedTrainsNote().renderPromptBlock()).isEmpty()
	}

	@Test
	fun `a cycle that skipped no offered train renders nothing, whatever the silent count`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = emptySet(), silent = true)
		note.recordCycle(skippedTrainIds = emptySet(), silent = true)

		assertThat(note.renderPromptBlock()).isEmpty()
	}

	@Test
	fun `a silent cycle names its skipped trains sorted by id and the count of silent cycles in a row`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T3"), silent = true)
		note.recordCycle(skippedTrainIds = setOf("T2", "T1"), silent = true)

		assertThat(note.renderPromptBlock()).isEqualTo(
			"=== TRAINS WITH NO ACCEPTED ROUTE REQUEST IN THE PREVIOUS CYCLE ===\n" +
				"Their NEXT SECTION was offered and no route request was accepted for them:\n" +
				"- T1\n" +
				"- T2\n" +
				"Cycles in a row without any command: 2\n"
		)
	}

	@Test
	fun `more than five trains are cut to five lines and an and-n-more line`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = (1..8).map { "T$it" }.toSet(), silent = true)

		val block = note.renderPromptBlock()

		assertThat(block).contains("- T1\n- T2\n- T3\n- T4\n- T5\nand 3 more\n")
		assertThat(block).doesNotContain("- T6")
	}

	@Test
	fun `a cycle that acted resets the silent count and drops the count line`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T1"), silent = true)
		note.recordCycle(skippedTrainIds = setOf("T2"), silent = false)

		val block = note.renderPromptBlock()

		assertThat(block).contains("- T2\n")
		assertThat(block).doesNotContain("T1")
		assertThat(block).doesNotContain("Cycles in a row")
	}

	@Test
	fun `a cycle with no cycle message keeps the trains and adds to the silent count`() {
		// A breaker skip or an agent-creation failure showed the model nothing, so it offered nothing: the trains of the
		// last cycle message stay, and the silence is counted.
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T1"), silent = true)
		note.recordCycle(skippedTrainIds = null, silent = true)

		assertThat(note.renderPromptBlock()).contains("- T1\nCycles in a row without any command: 2\n")
	}

	/**
	 * The accepted-`cancel_route` pin (traffic-simulation-expert review of PR #1647): the note's trains come from the
	 * production offer counter, which names the trains whose NEXT SECTION the message offered and that emitted no
	 * accepted `request_route` — so a train whose only accepted emission is a `cancel_route` is still named; and the
	 * count stays the silent-cycle count, for this acting cancel cycle gave a command and so adds nothing to it.
	 */
	@Test
	fun `a train whose only accepted emission is a cancel_route stays named in the note`() {
		val sinkHolder = SinkHolder()
		val history = CycleHistory(capacity = 0)
		val record =
			planOnce(
				adapter(
					emittingAgent(sinkHolder, DispatchAction.CancelRoute(TRAIN_ID)),
					sinkHolder = sinkHolder,
					cycleHistory = history
				)
			)

		assertThat(record.outcome).isEqualTo(TickOutcome.LLM_ACTIONS)
		assertThat(record.nextSectionOffers).isEqualTo(offers(offered = 1, TRAIN_ID))
		assertThat(history.skippedTrainsNote.renderPromptBlock()).isEqualTo(
			"=== TRAINS WITH NO ACCEPTED ROUTE REQUEST IN THE PREVIOUS CYCLE ===\n" +
				"Their NEXT SECTION was offered and no route request was accepted for them:\n" +
				"- $TRAIN_ID\n"
		)
	}

	@Test
	fun `the note names no cause and no idle bound`() {
		val note = SkippedTrainsNote()
		note.recordCycle(skippedTrainIds = setOf("T1"), silent = true)

		val block = note.renderPromptBlock().lowercase()

		listOf("timeout", "exception", "breaker", "idle", "watchdog", "bound", "because").forEach {
			assertThat(block, name = "the word '$it'").doesNotContain(it)
		}
	}

	@Test
	fun `the cycle history carries one note shared by its writer and its reader, also when the history is disabled`() {
		val history = CycleHistory(capacity = 0)
		history.skippedTrainsNote.recordCycle(skippedTrainIds = setOf("T1"), silent = true)

		assertThat(history.skippedTrainsNote.renderPromptBlock()).contains("- T1")
		assertThat(history.renderPromptBlock()).isEmpty()
	}

	private companion object {
		/** The offered train of the cancelled-`cancel_route` pin, mirroring the count tests' `zB → doA1` offer. */
		const val TRAIN_ID = "Train #4"

		/** The origin the offered NEXT SECTION hop starts at (the semaphore the block input approaches). */
		const val ORIGIN = "zB"

		/** The target the offered NEXT SECTION hop points at. */
		const val TARGET = "doA1"
	}

	/**
	 * The one-train observation the production offer counter counts from: `Train #4` approaches `zB` on `kB` with no
	 * path set up, so the cycle message offers the NEXT SECTION hop `zB → doA1` (the
	 * `SkippedNextSectionOfferCountTest` fixture, re-stated so the two packages' doubles stay independent).
	 */
	private val offeringObservation: DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					simTime = 100.0,
					trainPositions = listOf(trainPosition(TRAIN_ID, velocity = 5.0))
				),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs =
				listOf(
					BlockInputObservation(
						blockId = "kB",
						towardSemaphoreName = ORIGIN,
						state = TrackFacility.State.OCCUPIED,
						ownerTrainId = TRAIN_ID,
						isApproachingThisInput = true,
						pathSetUpTowardThisInput = false,
						pathAlreadyExtendedBeyond = false,
						candidateTargets = semaphoreCandidates(TARGET)
					)
				)
		)

	/** The expected count: [offered] offered hops and [skipped] trains left without an accepted `request_route`. */
	private fun offers(
		offered: Int,
		vararg skipped: String
	): NextSectionOfferCount =
		NextSectionOfferCount(offered = offered, skippedTrainIds = skipped.toSet(), skippedStandingAtSignal = 0)

	/** An agent whose cycle emits [actions] through [sinkHolder], then returns nothing. */
	private fun emittingAgent(
		sinkHolder: SinkHolder,
		vararg actions: DispatchAction
	): KoogDispatchAgent =
		mockk<KoogDispatchAgent>().also { agent ->
			coEvery { agent.decideAsync(any()) } coAnswers {
				actions.forEach { sinkHolder.emit(it) }
				emptyList()
			}
		}

	/** Plans one cycle on [offeringObservation] and returns the single tick it reports to [recorded]. */
	private fun planOnce(planAdapter: KoogAgentPlanAdapter): PlannerTickRecord {
		val recorded = mutableListOf<PlannerTickRecord>()
		planAdapter.addTickListener(PlannerTickListener { recorded.add(it) })
		runBlocking { planAdapter.plan(offeringObservation) }
		assertThat(recorded).hasSize(1)
		return recorded.single()
	}
}
