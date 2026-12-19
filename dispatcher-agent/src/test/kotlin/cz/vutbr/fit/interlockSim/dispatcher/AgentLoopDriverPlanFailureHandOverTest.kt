/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.emptySnapshot
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * A `plan()` that emits through the actuator tools and then throws (Issue #1481, fix round 1): its emissions go
 * over at the failing cycle's own observed tick, never with the next cycle's newer O and cycle id; a cancelled
 * `plan()` discards them.
 */
class AgentLoopDriverPlanFailureHandOverTest {
	private val handOff = RoutingHandOff()
	private val inbox = handOff.openRun()
	private var tick = 0L

	private val sensorPort: DispatchLoopSensorPort =
		mockk(relaxed = true) {
			every { snapshot() } answers {
				tick++
				DispatchLoopSnapshot.EMPTY.copy(tick = tick, snapshot = emptySnapshot(tick.toDouble()))
			}
		}
	private val controller: SimulationController =
		mockk(relaxed = true) { every { currentSpeedMultiplier() } returns 1.0 }

	/** Cycle 1 emits `approve_train T1` through the hand-off, as an actuator tool does, then throws [failure]. */
	private fun planner(failure: Throwable): DispatcherPlanner {
		var cycle = 0
		return mockk(relaxed = true) {
			coEvery { plan(any<DispatchObservation>()) } answers {
				cycle++
				if (cycle == 1) {
					handOff.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM, "tool")
					throw failure
				}
				listOf(HighLevelCommand.ApproveTrain("T2"))
			}
		}
	}

	private fun driver(planner: DispatcherPlanner) =
		AgentLoopDriver(
			perceptionPort = mockk(relaxed = true),
			planner = planner,
			commandQueue = DirectDecisionHandOff(),
			controller = controller,
			dispatchLoopSensorPort = sensorPort,
			cycleHandOff = handOff
		)

	@Test
	fun `emissions of a failing plan go over at the failing cycle's O and the next batch holds only its own`() {
		val driver = driver(planner(IllegalStateException("model failure")))

		assertFailure { runBlocking { driver.runCycle() } }.hasMessage("model failure")
		runBlocking { driver.runCycle() }

		val failing = inbox.take()
		val next = inbox.take()
		assertThat(failing.observedTick, name = "failing cycle's O").isEqualTo(1L)
		assertThat(failing.entries.map { it.decision }, name = "failing cycle's batch")
			.containsExactly(HighLevelCommand.ApproveTrain("T1"))
		assertThat(next.observedTick, name = "next cycle's O").isEqualTo(2L)
		assertThat(next.entries.map { it.decision }, name = "next cycle's batch")
			.containsExactly(HighLevelCommand.ApproveTrain("T2"))
	}

	@Test
	fun `emissions of a cancelled plan are discarded`() {
		val driver = driver(planner(CancellationException("run stopped")))

		assertFailure { runBlocking { driver.runCycle() } }.isInstanceOf(CancellationException::class)
		runBlocking { driver.runCycle() }

		val next = inbox.take()
		assertThat(next.observedTick, name = "next cycle's O").isEqualTo(2L)
		assertThat(next.entries.map { it.decision }, name = "next cycle's batch")
			.containsExactly(HighLevelCommand.ApproveTrain("T2"))
		assertThat(handOff.pendingBatches(), name = "batches left").isEqualTo(0)
	}
}
