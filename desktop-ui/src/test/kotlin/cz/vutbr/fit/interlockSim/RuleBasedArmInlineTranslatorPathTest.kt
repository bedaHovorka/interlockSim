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
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.command.ArmCommandExecution
import cz.vutbr.fit.interlockSim.command.InlineCommandPipeline
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The rule-based control arm of the agent stack (`shuntingLoop`, `barrierControlStep = true`) keeps the inline
 * translator path (Issue #1483; ADR part 1 §1 and §2, "Inline arms"): its high-level commands are translated on
 * the simulation thread inside the control step, after the barrier acquire, by the applier's own
 * [InlineCommandPipeline]. There is no high-level queue: no [RoutedPipeline] is published and the applier has no
 * routed drain. The arm's applier holds trains through the same [DefaultTrainLifecyclePort] the loop evaluates
 * at each control step. The example is built, never run; its O = N = D timing and outcome are pinned by the
 * #895 bracket and `ControlArmGoldenOutcomeTest`.
 */
class RuleBasedArmInlineTranslatorPathTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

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

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the rule-based arm translates its commands inline with no high-level queue`() {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopExample",
				ExampleNames.SHUNTING_LOOP
			)
		val applier = wiredApplier(context)

		assertThat(context.scope.publishedOrNull<RoutedPipeline>(), name = "high-level hand-off").isNull()
		assertThat(applier.field("routed"), name = "routed path").isNull()
		assertThat(applier.field("routedDrain"), name = "routed drain").isNull()
		assertThat(applier.field("pipeline"), name = "inline pipeline").isNotNull().isInstanceOf<InlineCommandPipeline>()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the rule-based arm holds through the port the loop evaluates`() {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopExample",
				ExampleNames.SHUNTING_LOOP
			)
		val loop = context.mainProcess as ShuntingLoop

		assertThat(loop.holdEvaluator, name = "hold evaluator").isNotNull().isInstanceOf<DefaultTrainLifecyclePort>()
		// Issue #1582: the applier's executor and hold port come from the shared factory together.
		val execution = wiredApplier(context).field("commandExecution") as ArmCommandExecution?
		assertThat(execution?.holdPort, name = "applier hold port").isSameInstanceAs(loop.holdEvaluator)
	}
}
