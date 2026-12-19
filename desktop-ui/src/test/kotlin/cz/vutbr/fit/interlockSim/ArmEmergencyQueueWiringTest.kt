/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1639 review): the V2 tools and the LLM planner reach the emergency queue the applier drains.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.closedOllamaEndpointModule
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The published emergency queue of the LLM arm (Issue #1639 review): `publishedAgentArmCommandExecution` publishes
 * the arm's execution, and the two lambdas built before the applier read the queue from it at call time
 * (`armEmergencyQueue`): the V2 tools' poster (`v2ToolInputsOf(...).emergencyPoster()`) and the planner's
 * `emergencyQueueSource` (`ExampleRegistry.createLlmPlanner`). Both must give the queue the applier's emergency
 * channel drains, or a tool's emergency cancel would never commit and the planner would miss its post.
 *
 * The examples are built, never run; the Ollama endpoint is the closed port (R51), so no model is reached. The
 * private fields are read by reflection, as `ArmRouteTableWiringTest` reads them.
 */
class ArmEmergencyQueueWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	override fun getOverrideModule(): Module = closedOllamaEndpointModule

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

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopAIExample:${ExampleNames.SHUNTING_LOOP_AI}",
			"createPrahaHlavniNadraziAIExample:${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}"
		]
	)
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the tools' poster and the planner read the emergency queue the applier drains`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context =
			createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName)
		val drained =
			(checkNotNull(wiredApplier(context).field("commandExecution")) as ArmCommandExecution).emergencyQueue

		val inputs = checkNotNull(context.scope.publishedOrNull<V2ToolInputs>()) { "no V2 inputs" }
		val poster = checkNotNull(inputs.emergencyPoster()) { "the tools have no emergency poster" }
		val planner = checkNotNull(context.scope.publishedOrNull<MeasuringPlanAdapter>()) { "no LLM planner" }.inner
		val plannerSource = planner.field("emergencyQueueSource") as Function0<*>

		assertThat(poster.field("queue"), name = "the tools' queue").isSameInstanceAs(drained)
		assertThat(plannerSource.invoke(), name = "the planner's queue").isSameInstanceAs(drained)
	}
}
