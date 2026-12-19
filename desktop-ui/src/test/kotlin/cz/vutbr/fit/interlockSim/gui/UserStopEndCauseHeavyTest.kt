/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isIn
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.RunFailureEnd
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.gui.SimulationController.SimulationStatus.STOPPED
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The #1549 invariant without a seam (Issue #1586): a user Stop that lands anywhere in a real GUI run -- before the
 * first event, while it runs, or after it ended on its own -- gives exactly one STOPPED, and the run is never
 * recorded as failed. Manual-only (`heavy-test`): the Stop lands at a different point in each repetition.
 */
@Tag("heavy-test")
@DisplayName("A user Stop anywhere in a run gives one STOPPED and never a failure (#1586, #1549)")
class UserStopEndCauseHeavyTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@RepeatedTest(REPEATS)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `one STOPPED and no failure, wherever the stop lands`(repetition: RepetitionInfo) {
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().guiExamples,
				get<SimulationContextFactory>(),
				ExampleNames.SHUNTING_LOOP,
				END_TIME
			)
		val emissions = AtomicInteger()
		val controller =
			SimulationController(onStateChanged = { if (it == STOPPED) emissions.incrementAndGet() })
				.apply { setSpeed(SimulationPacing.MAX_SPEED) }
		try {
			controller.start(context)
			// Spread the stop over the run: none, then up to ~half a second of a run of about 0.4 s at full speed.
			Thread.sleep((repetition.currentRepetition % STOP_SPREAD).toLong() * STOP_STEP_MILLIS)
			controller.stop()
			controller.awaitStopped()
		} finally {
			controller.stopAndAwaitStopped()
			context.close()
		}

		assertThat(emissions.get(), name = "STOPPED emissions").isEqualTo(1)
		assertThat(RunFailureEnd.guiRunEndCause(controller.lastRunEnd), name = "end cause")
			.isIn(RunEndCause.MANUAL_STOP, RunEndCause.NATURAL_COMPLETION)
	}

	private companion object {
		const val REPEATS = 300
		const val END_TIME = "20"
		const val STOP_SPREAD = 25
		const val STOP_STEP_MILLIS = 20L
	}
}
