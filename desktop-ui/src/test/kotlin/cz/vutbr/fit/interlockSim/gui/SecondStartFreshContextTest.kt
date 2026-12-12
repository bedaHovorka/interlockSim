/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.IntegrationKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.xml.XMLContextFactory
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * A GUI Start after Stop builds a fresh context from the kept recipe (Issue #1585, owner ruling R43): the example
 * with its arguments, or the XML file. Headless (no frame), so CI runs it: [FreshContextPerStart] is what
 * [Frame.startSimulation] asks for the context to start, and [SimulationController] runs it as the GUI does.
 *
 * The characterisation this replaces recorded today's behaviour before the change: a second
 * [SimulationController.start] of the SAME context, for a loop example and for a simgui run, raised no failure and
 * ran no step (#1571). The dispatcher runtime is single-use, like a kDisco `Simulation`: the first context's runtime
 * refuses a second start.
 */
@Tag("integration-test")
@DisplayName("Start after Stop runs a fresh context from the kept recipe (#1585 R43)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SecondStartFreshContextTest : IntegrationKoinTestBase() {
	@Test
	@DisplayName("a loop example started again runs a fresh context that steps, and its old runtime refuses a start")
	fun loopExampleSecondStartRunsAFreshContext() {
		val recipe = RunRecipe { loopExampleContext() }
		val starts = FreshContextPerStart()
		val first = recipe.build()
		val controller = fastController()

		assertThat(starts.contextForStart(first, recipe), name = "first Start").isSameInstanceAs(first)
		runToEnd(controller, first)
		val second = starts.contextForStart(first, null)
		runToEnd(controller, second)

		assertThat(second, name = "context of the second Start").isNotSameInstanceAs(first)
		assertThat(
			(second as DefaultSimulationContext)
				.mainProcess
				.let { it as ShuntingLoop }
				.getLatestObservation()
				.tick
		).isGreaterThan(0L)
		assertThat(controller.lastRunFinalPacedTime, name = "time the second run reached").isGreaterThan(0.0)
		assertThat(controller.lastRunFailure).isNull()
		val firstRuntime = checkNotNull((first as DefaultSimulationContext).scope.dispatcherRuntimeOrNull())
		assertFailure { firstRuntime.start() }.isInstanceOf(IllegalStateException::class)
		first.close()
		second.close()
	}

	@Test
	@DisplayName("a simgui run started again runs a fresh context that steps")
	fun simGuiSecondStartRunsAFreshContext() {
		val recipe = RunRecipe { xmlContext() }
		val starts = FreshContextPerStart()
		val first = recipe.build()
		val controller = fastController()

		starts.contextForStart(first, recipe)
		runUntilSteppedThenStop(controller, first)
		val second = starts.contextForStart(first, null)
		runUntilSteppedThenStop(controller, second)

		assertThat(second, name = "context of the second Start").isNotSameInstanceAs(first)
		assertThat(controller.lastRunFinalPacedTime, name = "time the second run reached").isGreaterThan(0.0)
		assertThat(controller.lastRunFailure).isNull()
		first.close()
		second.close()
	}

	@Test
	@DisplayName("without a recipe a second Start asks for the same context, as before")
	fun withoutARecipeTheSameContextIsReturned() {
		val starts = FreshContextPerStart()
		val context = xmlContext()

		starts.contextForStart(context, null)

		assertThat(starts.contextForStart(context, null)).isSameInstanceAs(context)
		context.close()
	}

	private fun loopExampleContext(): SimulationContext =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			ExampleNames.SHUNTING_LOOP,
			"20"
		)

	private fun xmlContext(): SimulationContext {
		val editing = TestFixtures.loadShuntingXml().use { XMLContextFactory().createContext(it) } as EditingContext
		return get<SimulationContextFactory>().createContext(editing)
	}

	private fun fastController() = SimulationController().apply { setSpeed(SimulationPacing.MAX_SPEED) }

	/** Starts [context] and waits (deadlock guard: the class timeout) until its run has ended. */
	private fun runToEnd(
		controller: SimulationController,
		context: SimulationContext
	) {
		controller.start(context)
		while (controller.runner != null) Thread.sleep(POLL_MILLIS)
	}

	/** Starts [context], waits until the run has advanced simulated time, then stops it. */
	private fun runUntilSteppedThenStop(
		controller: SimulationController,
		context: SimulationContext
	) {
		controller.start(context)
		while (controller.runner?.pacedSimulationTime()?.let { it > 0.0 } != true) Thread.sleep(POLL_MILLIS)
		controller.stop()
	}

	private companion object {
		const val POLL_MILLIS = 10L
	}
}
