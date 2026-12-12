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
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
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
 * Characterisation of today's second Start (Issue #1585, owner ruling R43): a second
 * [SimulationController.start] of the SAME context after its first run ended runs no simulation step.
 * The run raises no failure; it just does not step (#1571). Recorded before the R43 change, which
 * replaces the reuse with a fresh context per Start.
 */
@Tag("integration-test")
@DisplayName("Second Start of one context today (characterisation, #1585 R43)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SecondStartCharacterisationTest : IntegrationKoinTestBase() {
	@Test
	@DisplayName("a loop example started again on its context does not step")
	fun loopExampleSecondStartDoesNotStep() {
		val context = loopExampleContext()
		val loop = context.mainProcess as ShuntingLoop
		val controller = fastController()

		runToEnd(controller, context)
		val ticksOfRunOne = loop.getLatestObservation().tick
		assertThat(controller.lastRunFinalPacedTime).isGreaterThan(0.0)

		runToEnd(controller, context)

		assertThat(loop.getLatestObservation().tick, "ticks after the second Start").isEqualTo(ticksOfRunOne)
		assertThat(controller.lastRunFinalPacedTime, "time the second run reached").isEqualTo(0.0)
		assertThat(controller.lastRunFailure).isNull()
	}

	@Test
	@DisplayName("a simgui run started again on its context does not step")
	fun simGuiSecondStartDoesNotStep() {
		val context = xmlContext()
		val controller = fastController()

		runUntilSteppedThenStop(controller, context)
		assertThat(controller.lastRunFinalPacedTime).isGreaterThan(0.0)

		runToEnd(controller, context)

		assertThat(controller.lastRunFinalPacedTime, "time the second run reached").isEqualTo(0.0)
		assertThat(controller.lastRunFailure).isNull()
	}

	private fun loopExampleContext() =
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
