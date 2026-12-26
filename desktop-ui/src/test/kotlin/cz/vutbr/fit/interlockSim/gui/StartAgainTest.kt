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

import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.IntegrationKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Simulation → "Start again" (Issue #1585 PR 2, ruling F4): enabled only after a stopped run that kept a recipe, it
 * calls `Frame.startSimulation()`, which runs a fresh context from the recipe (owner ruling R43). Headless (no
 * frame), so CI runs it: [FreshContextPerStart] decides both the enabled state ([FreshContextPerStart.canStartAgain])
 * and the context the Start again runs, and [SimulationController] runs it as the GUI does. The fresh run has truly
 * fresh state: a new context, a new dispatcher runtime, and it steps.
 */
@Tag("integration-test")
@DisplayName("Simulation > Start again runs a fresh context after a stopped run with a recipe (#1585 F4)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class StartAgainTest : IntegrationKoinTestBase() {
	@Test
	@DisplayName("enabled only after the stopped run of a kept recipe; it runs a new context with a new runtime")
	fun startAgainAfterAStoppedRunRunsAFreshContext() {
		val recipe = RunRecipe { loopExampleContext() }
		val starts = FreshContextPerStart()
		val first = recipe.build()
		val controller = SimulationController().apply { setSpeed(SimulationPacing.MAX_SPEED) }

		assertThat(starts.canStartAgain(first, running = false), name = "before the first Start").isFalse()
		starts.contextForStart(first, recipe)
		assertThat(starts.canStartAgain(first, running = true), name = "while the first run runs").isFalse()
		runToEnd(controller, first)
		assertThat(starts.canStartAgain(first, running = false), name = "after the first run stopped").isTrue()

		val second = starts.contextForStart(first, null)
		assertThat(starts.canStartAgain(second, running = true), name = "while the second run runs").isFalse()
		runToEnd(controller, second)

		assertThat(second, name = "context of Start again").isNotSameInstanceAs(first)
		val firstRuntime = (first as DefaultSimulationContext).scope.dispatcherRuntimeOrNull()
		val secondRuntime = (second as DefaultSimulationContext).scope.dispatcherRuntimeOrNull()
		assertThat(secondRuntime, name = "runtime of Start again").isNotNull()
		assertThat(secondRuntime, name = "runtime of Start again").isNotSameInstanceAs(firstRuntime)
		assertThat((second.mainProcess as ShuntingLoop).getLatestObservation().tick, name = "ticks of the run")
			.isGreaterThan(0L)
		assertThat(controller.lastRunEnd?.failure).isNull()
		assertThat(starts.canStartAgain(second, running = false), name = "after the second run stopped").isTrue()
		first.close()
		second.close()
	}

	@Test
	@DisplayName("never enabled for a run without a recipe")
	fun startAgainNeedsARecipe() {
		val starts = FreshContextPerStart()
		val context = loopExampleContext()

		starts.contextForStart(context, null)

		assertThat(starts.canStartAgain(context, running = false), name = "stopped run without a recipe").isFalse()
		assertThat(starts.canStartAgain(null, running = false), name = "no context shown").isFalse()
		context.close()
	}

	private fun loopExampleContext(): SimulationContext =
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			ExampleNames.SHUNTING_LOOP,
			"20"
		)

	/**
	 * Starts [context] and waits, bounded, until its run has ended: a stall fails with a reason, not only by the
	 * class timeout.
	 */
	private fun runToEnd(
		controller: SimulationController,
		context: SimulationContext
	) {
		controller.start(context)
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RUN_END_SECONDS)
		while (controller.runner != null) {
			check(System.nanoTime() < deadline) { "The run did not end within $RUN_END_SECONDS s" }
			Thread.sleep(POLL_MILLIS)
		}
	}

	private companion object {
		const val POLL_MILLIS = 10L

		/** The bound on [runToEnd]'s wait: far longer than an example's run, far under the class timeout. */
		const val RUN_END_SECONDS = 30L
	}
}
