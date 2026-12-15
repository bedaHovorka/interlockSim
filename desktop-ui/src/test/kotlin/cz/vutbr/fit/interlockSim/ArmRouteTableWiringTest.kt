/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1588, PR 1): the route table in production, by arm (owner ruling R44).
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedReplayFeeder
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Which route table each arm of `ExampleRegistry.wireDispatcherAgent` reads (Issue #1588, PR 1; owner ruling R44):
 *
 * - The LLM arm (console and GUI) reads the table built at wiring by the public entry `buildRouteTable`: one
 *   instance for the routed pipeline's translator, the applier's inline translator and the hold port.
 * - Its replay reads the same instance in the routed pipeline and in the replay feeder.
 * - The planner-less arm (the rule-based control arms, console and GUI) keeps [RouteTable.EMPTY] in the translator
 *   and the hold port: no table is built there.
 *
 * The examples are built, never run, so no model is needed. The private fields are read by reflection, as
 * `LlmExamplesLeaveActuatorCommandQueueTest` reads them.
 */
class ArmRouteTableWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun build(
		factoryMethod: String,
		exampleName: String
	): DefaultSimulationContext =
		createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName)

	private fun Any.field(name: String): Any? {
		val field =
			generateSequence<Class<*>>(javaClass) { it.superclass }
				.firstNotNullOfOrNull { type -> type.declaredFields.firstOrNull { it.name == name } }
				?: error("${javaClass.simpleName} has no field $name")
		field.isAccessible = true
		return field.get(this)
	}

	private fun wiredApplier(context: DefaultSimulationContext): DispatchDecisionApplier {
		val wired = checkNotNull((context.mainProcess as ShuntingLoop).controlStepListener) { "no control step" }
		val listener = (wired as? IdleWorkWatchdogStep)?.delegate ?: wired
		val field =
			checkNotNull(
				listener.javaClass.declaredFields.firstOrNull {
					DispatchDecisionApplier::class.java.isAssignableFrom(it.type)
				}
			) { "the control step captures no applier" }
		field.isAccessible = true
		return field.get(listener) as DispatchDecisionApplier
	}

	/** The table the applier's inline translator reads. */
	private fun inlineTable(applier: DispatchDecisionApplier): Any? =
		checkNotNull(applier.field("pipeline")).field("routeTable")

	/** The table the hold port's far-side rule reads. */
	private fun holdPortTable(applier: DispatchDecisionApplier): Any? {
		val port = checkNotNull(checkNotNull(applier.field("commandExecutor")).field("trainLifecyclePort"))
		return (port.field("routeTable") as () -> Any?).invoke()
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createShuntingLoopAIGuiExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createCervenyUjezdAIExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createPrahaHlavniNadraziAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}"
		]
	)
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the LLM arm reads one table built at wiring in its translators and its hold port`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context = build(factoryMethod, exampleName)
		val pipeline = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>()) { "no routed pipeline" }
		val applier = wiredApplier(context)

		val table = pipeline.field("routeTable") as RouteTable
		assertThat(table.pairs, name = "elementary pairs of the built table").isNotEmpty()
		assertThat(table, name = "the built table").isEqualTo(buildRouteTable(context))
		assertThat(inlineTable(applier), name = "inline translator's table").isSameInstanceAs(table)
		assertThat(holdPortTable(applier), name = "hold port's table").isSameInstanceAs(table)
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopExample:${ExampleNames.SHUNTING_LOOP}",
			"createShuntingLoopGuiExample:${ExampleNames.SHUNTING_LOOP}",
			"createCervenyUjezdExample:${ExampleNames.CERVENY_UJEZD}",
			"createPrahaHlavniNadraziGuiExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI}"
		]
	)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the planner-less arm keeps the empty table in its translator and its hold port`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context = build(factoryMethod, exampleName)
		val applier = wiredApplier(context)

		assertThat(context.scope.publishedOrNull<RoutedPipeline>(), name = "routed pipeline").isNull()
		assertThat(inlineTable(applier), name = "inline translator's table").isSameInstanceAs(RouteTable.EMPTY)
		assertThat(holdPortTable(applier), name = "hold port's table").isSameInstanceAs(RouteTable.EMPTY)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a replay reads the one built table in its routed pipeline and its feeder`() {
		val header =
			checkNotNull(
				get<ExampleRegistry>().runningReplayHeaderOf(
					ExampleNames.SHUNTING_LOOP_AI,
					0L,
					effectiveIdleBoundSimSeconds(get<DispatcherModelProfile>())
				)
			)
		val recording =
			CommandStreamRecording(
				header = header,
				requestedEndTime = REPLAY_END_TIME,
				trains = emptyList(),
				commands = emptyList(),
				outcome = ReplayOutcome(emptyList(), emptyMap(), emptyList(), emptyMap())
			)
		val context =
			get<ExampleRegistry>().replayContext(get<SimulationContextFactory>(), ExampleNames.SHUNTING_LOOP_AI, recording)
				as DefaultSimulationContext
		val pipeline = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>()) { "no routed pipeline" }
		val feeder = checkNotNull(context.scope.publishedOrNull<RoutedReplayFeeder>()) { "no replay feeder" }

		val table = pipeline.field("routeTable") as RouteTable
		assertThat(table.pairs, name = "elementary pairs of the built table").isNotEmpty()
		assertThat(checkNotNull(feeder.field("replayer")).field("routeTable"), name = "feeder's table")
			.isNotNull()
			.isSameInstanceAs(table)
		assertThat(holdPortTable(wiredApplier(context)), name = "hold port's table").isSameInstanceAs(table)
	}

	private companion object {
		const val REPLAY_END_TIME = 60.0
	}
}
