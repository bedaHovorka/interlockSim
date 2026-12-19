/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Admission cap of the rule-based dispatchers the agent stack builds (Issue #1303).
 *
 * Contexts are built, never run, so no Ollama call, GUI window or driver thread starts.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.RuleBasedPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.testutil.CERVENY_UJEZD_STATION_CAPACITY
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Pins the admission cap of every [RuleBasedDispatcher] the dispatcher-agent stack builds: the
 * rule-based planner of the control arms (`shuntingLoop`, `cervenyUjezd`), and the capacity the
 * LLM arms (`shuntingLoopAI`, `cervenyUjezdAI`) publish for their prompt (they have no rule
 * fallback since Issue #1413). Each takes its own station's capacity — 4 on
 * Červený Újezd, 2 on vyhybna — instead of the vyhybna default
 * [RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS].
 *
 * The cap is read from the planner the context's [AgentLoopDriver] actually runs, and the
 * two-context tests build both stations in one Koin application (the way a GUI session starts
 * one example after another), in both orders, so a capacity leaking from one context to the next
 * would show.
 */
@DisplayName("Agent-stack rule-based dispatchers take the station capacity (#1303)")
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class StationCapacityDispatcherWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun build(
		map: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext>,
		exampleName: String
	): DefaultSimulationContext = createExampleContextFromMap(map, get<SimulationContextFactory>(), exampleName).tracked()

	private fun console(exampleName: String) = build(get<ExampleRegistry>().examples, exampleName)

	private fun gui(exampleName: String) = build(get<ExampleRegistry>().guiExamples, exampleName)

	/** The rule-based planner the driver of a control-arm context runs. */
	private fun ruleBasedPlanner(ctx: DefaultSimulationContext): RuleBasedPlanAdapter {
		val planner = checkNotNull(ctx.scope.publishedOrNull<AgentLoopDriver>()).planner
		assertThat(planner).isInstanceOf<RuleBasedPlanAdapter>()
		return planner as RuleBasedPlanAdapter
	}

	/** The dispatcher behind the rule-based planner of a control-arm context. */
	private fun ruleBasedPlannerDispatcher(ctx: DefaultSimulationContext): RuleBasedDispatcher {
		val dispatcher = ruleBasedPlanner(ctx).dispatcher
		assertThat(dispatcher).isInstanceOf<RuleBasedDispatcher>()
		return dispatcher as RuleBasedDispatcher
	}

	/**
	 * The station capacity an LLM-arm context publishes for its agent's prompt. Issue #1413 removed the
	 * rule fallback these tests pinned before, so the LLM arm has no dispatcher whose cap could drift;
	 * the published capacity is what the prompt states and the applier enforces.
	 */
	private fun llmStationCapacity(ctx: DefaultSimulationContext): Int {
		val planner = checkNotNull(ctx.scope.publishedOrNull<AgentLoopDriver>()).planner
		assertThat(planner).isInstanceOf<MeasuringPlanAdapter>()
		return checkNotNull(ctx.scope.publishedOrNull<StationCapacity>()).value
	}

	/** Five queued trains and an empty station: a dispatcher approves exactly as many as its cap. */
	private fun fiveQueuedTrainsOnAnEmptyStation(): DispatchObservation =
		DispatchObservation.from(
			simTime = 0.0,
			trainPositions = emptyList(),
			unapprovedTrains = (1..FIVE_TRAINS).map { QueuedTrainObservation("T$it", "out", "in") },
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	private fun approvals(count: Int): List<HighLevelCommand> = (1..count).map { HighLevelCommand.ApproveTrain("T$it") }

	@Test
	fun `cervenyUjezd control arm admits up to the four-track station capacity`() {
		val ctx = console(ExampleNames.CERVENY_UJEZD)

		assertThat(ruleBasedPlannerDispatcher(ctx).maxConcurrentTrains).isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
		assertThat(runBlocking { ruleBasedPlanner(ctx).plan(fiveQueuedTrainsOnAnEmptyStation()) })
			.containsExactly(*approvals(CERVENY_UJEZD_STATION_CAPACITY).toTypedArray())
	}

	@Test
	fun `cervenyUjezd GUI arm plans with the four-track station capacity`() {
		assertThat(ruleBasedPlannerDispatcher(gui(ExampleNames.CERVENY_UJEZD)).maxConcurrentTrains)
			.isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
	}

	@Test
	fun `cervenyUjezdAI publishes the four-track station capacity for its agent`() {
		assertThat(llmStationCapacity(console(ExampleNames.CERVENY_UJEZD_AI))).isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
	}

	@Test
	fun `cervenyUjezdAI GUI arm publishes the four-track station capacity`() {
		assertThat(llmStationCapacity(gui(ExampleNames.CERVENY_UJEZD_AI)))
			.isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
	}

	@Test
	fun `vyhybna arms keep the two-track cap`() {
		assertThat(ruleBasedPlannerDispatcher(console(ExampleNames.SHUNTING_LOOP)).maxConcurrentTrains)
			.isEqualTo(VYHYBNA_STATION_CAPACITY)
		assertThat(llmStationCapacity(console(ExampleNames.SHUNTING_LOOP_AI)))
			.isEqualTo(VYHYBNA_STATION_CAPACITY)
	}

	@Test
	fun `Cerveny Ujezd then vyhybna in one Koin application each plan with their own capacity`() {
		val cervenyUjezd = console(ExampleNames.CERVENY_UJEZD)
		val vyhybna = console(ExampleNames.SHUNTING_LOOP)

		assertThat(ruleBasedPlannerDispatcher(cervenyUjezd).maxConcurrentTrains, "Cerveny Ujezd")
			.isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
		assertThat(ruleBasedPlannerDispatcher(vyhybna).maxConcurrentTrains, "vyhybna")
			.isEqualTo(VYHYBNA_STATION_CAPACITY)
	}

	@Test
	fun `vyhybna then Cerveny Ujezd in one Koin application each plan with their own capacity`() {
		val vyhybna = console(ExampleNames.SHUNTING_LOOP)
		val cervenyUjezd = console(ExampleNames.CERVENY_UJEZD)

		assertThat(ruleBasedPlannerDispatcher(vyhybna).maxConcurrentTrains, "vyhybna")
			.isEqualTo(VYHYBNA_STATION_CAPACITY)
		assertThat(ruleBasedPlannerDispatcher(cervenyUjezd).maxConcurrentTrains, "Cerveny Ujezd")
			.isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
	}

	@Test
	fun `LLM fallbacks of Cerveny Ujezd and vyhybna in one Koin application each take their own capacity`() {
		val cervenyUjezd = console(ExampleNames.CERVENY_UJEZD_AI)
		val vyhybna = console(ExampleNames.SHUNTING_LOOP_AI)
		val cervenyUjezdAgain = console(ExampleNames.CERVENY_UJEZD_AI)

		assertThat(llmStationCapacity(cervenyUjezd), "Cerveny Ujezd")
			.isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
		assertThat(llmStationCapacity(vyhybna), "vyhybna")
			.isEqualTo(VYHYBNA_STATION_CAPACITY)
		assertThat(llmStationCapacity(cervenyUjezdAgain), "Cerveny Ujezd after vyhybna")
			.isEqualTo(CERVENY_UJEZD_STATION_CAPACITY)
	}

	private companion object {
		/** vyhybna.xml has two parallel station tracks (k1, k2). */
		const val VYHYBNA_STATION_CAPACITY = 2

		const val FIVE_TRAINS = 5
	}
}
