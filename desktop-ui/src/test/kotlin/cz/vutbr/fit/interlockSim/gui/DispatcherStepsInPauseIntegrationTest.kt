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
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationPacing
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.DispatcherThreads
import cz.vutbr.fit.interlockSim.testutil.IntegrationKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.isSuspendedInPause
import cz.vutbr.fit.interlockSim.testutil.waitUntil
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.get
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * The dispatcher works while the user steps a paused run, and a Stop in Pause does not wait for it (Issue #1954).
 * The run is never resumed: only "Step Time" moves it. Headless, on the real GUI example with its dispatcher thread;
 * conditions decide, the class timeout is a deadlock guard.
 */
@Tag("integration-test")
@DisplayName("The dispatcher works during steps in Pause (#1954)")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class DispatcherStepsInPauseIntegrationTest : IntegrationKoinTestBase() {
	/** A GUI run of `shuntingLoop` that started paused, moved by [step] only. */
	private inner class PausedRun : AutoCloseable {
		val context: DefaultSimulationContext =
			createExampleContextFromMap(
				get<ExampleRegistry>().guiExamples,
				get<SimulationContextFactory>(),
				ExampleNames.SHUNTING_LOOP,
				END_TIME.toString()
			).tracked()
		val loop = checkNotNull(context.mainProcess) as ShuntingLoop
		val controller =
			SimulationController().apply {
				setSpeed(SimulationPacing.MAX_SPEED)
				startPaused = true
			}

		/** The thread that consumed each step request. */
		val stepConsumers: MutableList<Thread> = Collections.synchronizedList(mutableListOf())
		private val driver = checkNotNull(context.scope.agentDriverLoopOrNull())
		val simThread: Thread

		init {
			controller.start(context)
			try {
				val runner = checkNotNull(controller.runner)
				listOf(SimulationRunner.PROP_STEP_TIME_REQUESTED, SimulationRunner.PROP_STEP_EVENT_REQUESTED).forEach { name ->
					runner.addPropertyChangeListener(name) { event ->
						if (event.newValue == null || event.newValue == false) stepConsumers += Thread.currentThread()
					}
				}
				var held: Thread? = null
				// Only the thread of this run can hold in Pause: every test here ends its own run.
				waitUntil {
					held =
						Thread.getAllStackTraces().keys.firstOrNull { it.name.startsWith(SIM_THREAD_PREFIX) && isSuspendedInPause(it) }
					held != null
				}
				simThread = checkNotNull(held)
			} catch (e: Throwable) {
				controller.stop()
				throw e
			}
		}

		/** One "Step Time" of a control step; returns when the run holds again. */
		fun step() = request { it.requestStepTime(CONTROL_STEP_SECONDS) }

		/** One "Step Event"; returns when the run holds again. */
		fun stepEvent() = request { it.requestStepEvent() }

		private fun request(step: (SimulationRunner) -> Unit) {
			val consumed = stepConsumers.size
			step(checkNotNull(controller.runner))
			waitUntil { stepConsumers.size > consumed && isSuspendedInPause(simThread) }
		}

		/**
		 * Waits for two more driver cycle attempts than now; AgentDriverLoop.cycleCount grows on every attempt, also
		 * for a no-op. Two absorb the at most one pending no-op cycle that precedes the cycle serving the last step. A
		 * driver parked inside the pause freezes its counter and fails here; whether an attempt really serves a step is
		 * pinned by the outcome assertions of the trains, not by this gate.
		 */
		fun awaitDriver() {
			val served = driver.cycleCount + 2
			val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GUARD_MILLIS)
			while (driver.cycleCount < served) {
				check(System.nanoTime() < deadline) { "The dispatcher sleeps in Pause: cycle ${driver.cycleCount} did not end" }
				Thread.sleep(1)
			}
		}

		/**
		 * Whether a train waits for the dispatcher alone: queued before an empty station, or standing before a signal as
		 * the only train in it. No other train is in its way, so a long wait is a dispatcher that sleeps.
		 */
		fun firstTrainWaits(): Boolean {
			val observation = loop.getLatestObservation()
			return when (loop.getApprovedTrains().size) {
				0 -> observation.queuedTrains.isNotEmpty()
				1 -> observation.snapshot.trainPerceptions.any { it.velocity == 0.0 && it.signalAheadAspect == Signal.STOP }
				else -> false
			}
		}

		override fun close() {
			controller.stop()
			waitUntil { controller.runner == null }
			assertThat(DispatcherThreads.joinAll(GUARD_MILLIS), name = "dispatcher threads alive").isEmpty()
		}
	}

	@Test
	fun `trains get their routes while only steps move the run`() {
		PausedRun().use { run ->
			var steps = 0
			var idleSteps = 0
			var longestIdle = 0
			while (run.loop.getTrainsExited() == 0 && steps < MAX_STEPS) {
				run.step()
				run.awaitDriver()
				steps++
				idleSteps = if (run.firstTrainWaits()) idleSteps + 1 else 0
				longestIdle = maxOf(longestIdle, idleSteps)
			}

			assertThat(longestIdle, name = "steps in a row a lone train waited").isLessThanOrEqualTo(FEW_CONTROL_STEPS)
			assertThat(run.loop.getTrainsExited(), name = "trains that got all their routes, in steps only").isGreaterThan(0)
			assertThat(checkNotNull(run.controller.runner).isPaused, name = "never resumed").isTrue()
			assertThat(run.stepConsumers.distinct(), name = "threads that consumed a step").containsOnly(run.simThread)
		}
	}

	@Test
	fun `only the simulation thread consumes a step event`() {
		PausedRun().use { run ->
			repeat(STEP_EVENTS) {
				run.stepEvent()
				run.awaitDriver()
			}

			assertThat(run.stepConsumers.size, name = "consumed step events").isEqualTo(STEP_EVENTS)
			assertThat(run.stepConsumers.distinct(), name = "threads that consumed a step").containsOnly(run.simThread)
		}
	}

	@Test
	fun `a stop in Pause ends without a time-out of the dispatcher join`() {
		val run = PausedRun()
		run.use {
			repeat(2) { run.step() }
		}

		assertThat(run.controller.lastRunJoinTimeoutSeconds, name = "join time-out").isNull()
	}

	private companion object {
		const val END_TIME = 3_600L
		const val CONTROL_STEP_SECONDS = 2.0

		/** 400 simulated seconds; the first train of the example needs far less with a dispatcher that works. */
		const val MAX_STEPS = 200
		const val FEW_CONTROL_STEPS = 5
		const val STEP_EVENTS = 10

		/** The name prefix of the runner's simulation thread (pinned by PacedGuiRunTest). */
		const val SIM_THREAD_PREFIX = "SimulationRunner-sim"
		const val GUARD_MILLIS = 30_000L
	}
}
