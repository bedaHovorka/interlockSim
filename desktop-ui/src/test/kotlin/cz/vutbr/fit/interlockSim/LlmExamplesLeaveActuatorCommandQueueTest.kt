/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): every LLM example served by wireDispatcherAgent has left the ActuatorCommandQueue.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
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
 * "Nothing takes the old path" (Issue #1481; ADR part 1, "Named tests", row "R8 threaded stamps"): every LLM
 * example that `ExampleRegistry.wireDispatcherAgent` serves, console and GUI, routes its decisions through the
 * routing thread and never posts one to the `ActuatorCommandQueue`:
 *
 * - the actuator tools' poster is the context's [RoutingHandOff], not the queue;
 * - the driver hands each cycle over to that hand-off;
 * - the applier drains the routed low-level queue of the published [RoutedPipeline], whose hand-off it is.
 *
 * The rule-based control arm keeps the inline path: no hand-off, no routed pipeline. The examples are built,
 * never run, so no model is needed.
 */
class LlmExamplesLeaveActuatorCommandQueueTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun build(
		factoryMethod: String,
		exampleName: String
	): DefaultSimulationContext =
		createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName)

	private fun Any.field(name: String): Any? {
		val field = javaClass.getDeclaredField(name)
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

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createShuntingLoopAIGuiExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createCervenyUjezdAIExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createCervenyUjezdAIGuiExample:${ExampleNames.CERVENY_UJEZD_AI}",
			"createPrahaHlavniNadraziAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}",
			"createPrahaHlavniNadraziAIGuiExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}"
		]
	)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `an LLM example routes every decision through the routing thread`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context = build(factoryMethod, exampleName)
		val scope = context.scope

		val pipeline = scope.publishedOrNull<RoutedPipeline>()
		assertThat(pipeline, name = "published routed pipeline").isNotNull()
		val handOff = scope.get<RoutingHandOff>()
		assertThat(checkNotNull(pipeline).handOff, name = "pipeline hand-off").isSameInstanceAs(handOff)
		assertThat(scope.get<KoogAgentFactory>().field("emissionPoster"), name = "actuator tools' poster")
			.isSameInstanceAs(handOff)
		assertThat(checkNotNull(scope.publishedOrNull<AgentLoopDriver>()).field("cycleHandOff"), name = "driver hand-off")
			.isSameInstanceAs(handOff)
		assertThat(wiredApplier(context).field("routed"), name = "applier routed path").isSameInstanceAs(pipeline)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the rule-based control arm keeps the inline path`() {
		val context = build("createShuntingLoopExample", ExampleNames.SHUNTING_LOOP)

		assertThat(context.scope.publishedOrNull<RoutedPipeline>(), name = "routed pipeline").isNull()
		assertThat(checkNotNull(context.scope.publishedOrNull<AgentLoopDriver>()).field("cycleHandOff"), name = "driver")
			.isNull()
		assertThat(wiredApplier(context).field("routed"), name = "applier routed path").isNull()
	}
}
