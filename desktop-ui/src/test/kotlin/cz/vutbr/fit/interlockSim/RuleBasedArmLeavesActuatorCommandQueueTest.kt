/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.runWithItsDispatcher
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The rule-based arms of the agent stack leave the `ActuatorCommandQueue` (Issue #1483; ADR part 1 §1): the driver
 * hands each cycle's decisions to the simulation thread through a [DirectDecisionHandOff], which the applier
 * drains after the barrier acquire (the lock-stepped console arm) and translates inline. Neither end is the
 * context's [ActuatorCommandQueue], so after the LLM arms (#1481) the only producer left in a run is the
 * `DispatchTickLoop` family (#1440).
 */
class RuleBasedArmLeavesActuatorCommandQueueTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun build(
		factoryMethod: String,
		exampleName: String,
		endTime: String = "60"
	): DefaultSimulationContext =
		createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName, endTime)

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
			"createShuntingLoopExample:${ExampleNames.SHUNTING_LOOP}",
			"createCervenyUjezdExample:${ExampleNames.CERVENY_UJEZD}",
			"createShuntingLoopGuiExample:${ExampleNames.SHUNTING_LOOP}",
			"createCervenyUjezdGuiExample:${ExampleNames.CERVENY_UJEZD}"
		]
	)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a rule-based arm hands its decisions over directly and never through the queue`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context = build(factoryMethod, exampleName)
		val queue = context.scope.get<ActuatorCommandQueue>()

		val poster = checkNotNull(context.scope.publishedOrNull<AgentLoopDriver>()).field("commandQueue")
		val source = wiredApplier(context).field("queue")

		assertThat(poster, name = "driver's poster").isNotNull().isInstanceOf<DirectDecisionHandOff>()
		assertThat(poster, name = "driver's poster").isNotSameInstanceAs(queue)
		assertThat(source, name = "applier's source").isSameInstanceAs(poster)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the lock-stepped rule-based arm dispatches its run through the hand-off`() {
		val context = build("createShuntingLoopExample", ExampleNames.SHUNTING_LOOP, endTime = "600")
		val loop = context.mainProcess as ShuntingLoop

		context.runWithItsDispatcher()

		assertThat(loop.getTrainsExited(), name = "trains exited").isGreaterThan(0)
		assertThat(loop.getAllBlockTransitions().values.sum(), name = "block transitions").isGreaterThan(0)
	}
}
