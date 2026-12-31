/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.SettledPictureGate
import cz.vutbr.fit.interlockSim.dispatcher.SnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.emptySnapshot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The gate of Issue #1833 on the real driver, hand-off, routing thread and applier. The test thread is the simulation
 * thread and the driver thread in turn, so each order of observation and drain is exact.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class SettledPictureRoutedTest {
	/** What the planner of cycle 1, 2, ... does; a cycle beyond the list decides nothing. */
	private var cycles: List<() -> List<HighLevelCommand>> = emptyList()
	private val observed = mutableListOf<Long>()
	private val controller: SimulationController =
		mockk(relaxed = true) { every { currentSpeedMultiplier() } returns 1.0 }

	/** The observation the driver reads: the harness's tick, or an older one a test pins. */
	private var pinnedTick: Long? = null

	private fun driver(harness: RoutingHarness): AgentLoopDriver {
		val sensor: DispatchLoopSensorPort =
			mockk(relaxed = true) {
				every { snapshot() } answers {
					val tick = pinnedTick ?: harness.tick
					DispatchLoopSnapshot.EMPTY.copy(tick = tick, snapshot = emptySnapshot(tick.toDouble()))
				}
			}
		val planner: DispatcherPlanner =
			mockk(relaxed = true) {
				coEvery { plan(any<DispatchObservation>()) } answers {
					val index = observed.size
					observed += pinnedTick ?: harness.tick
					cycles.getOrNull(index)?.invoke().orEmpty()
				}
			}
		return AgentLoopDriver(
			perceptionPort = mockk(relaxed = true),
			planner = planner,
			commandQueue = DirectDecisionHandOff(),
			controller = controller,
			dispatchLoopSensorPort = sensor,
			snapshotSignal =
				object : SnapshotSignal {
					override fun signal() = Unit

					override fun await() = true
				},
			cycleHandOff = harness.pipeline.handOff,
			settledPicture = harness.pipeline.current.settledPicture
		)
	}

	private fun AgentLoopDriver.cycle(): Boolean = runBlocking { runCycle() }

	private fun approve(train: String): () -> List<HighLevelCommand> = { listOf(HighLevelCommand.ApproveTrain(train)) }

	@Test
	fun `a cycle after an acting one starts only on the observation after its drain`() {
		RoutingHarness().use { harness ->
			cycles = listOf(approve("T1"))
			val driver = driver(harness)
			harness.step()

			assertThat(driver.cycle(), name = "acting cycle").isTrue()
			check(harness.awaitPosted())
			assertThat(driver.cycle(), name = "O = D - 1, before the drain").isFalse()
			val drained = harness.step()
			pinnedTick = drained - 1
			assertThat(driver.cycle(), name = "O = D - 1, after the drain").isFalse()
			pinnedTick = null
			assertThat(driver.cycle(), name = "O = D").isFalse()
			harness.step()
			assertThat(driver.cycle(), name = "O = D + 1").isTrue()

			assertThat(harness.admitted).containsExactly("T1")
			assertThat(observed, name = "observations of the cycles").containsExactly(drained - 1, drained + 1)
			// Issue #1954: neither a refused observation nor a done cycle waits for a pause.
			coVerify(exactly = 0) { controller.awaitIfPaused() }
		}
	}

	@Test
	fun `a cycle waits while the routing thread still holds the batch`() {
		val release = CountDownLatch(1)
		val hooks =
			object : RoutingThreadHooks {
				override fun beforePost(batch: LowLevelBatch) = check(RoutingHarness.await(release))
			}
		RoutingHarness(hooks).use { harness ->
			cycles = listOf(approve("T1"))
			val driver = driver(harness)
			harness.step()
			assertThat(driver.cycle(), name = "acting cycle").isTrue()

			repeat(2) {
				harness.step()
				assertThat(driver.cycle(), name = "batch not posted").isFalse()
			}
			release.countDown()
			check(harness.awaitPosted())
			harness.step()
			assertThat(driver.cycle(), name = "O = D").isFalse()
			harness.step()
			assertThat(driver.cycle(), name = "O = D + 1").isTrue()
		}
	}

	@Test
	fun `a batch refused whole at translation is settled by the drain that reports it`() {
		RoutingHarness().use { harness ->
			// The empty route table knows no train, so the translator refuses the command and nothing is queued.
			cycles = listOf({ listOf(HighLevelCommand.SetRoute("T1", "nowhere", null)) })
			val driver = driver(harness)
			harness.step()
			assertThat(driver.cycle(), name = "acting cycle").isTrue()
			check(harness.awaitPosted())
			harness.step()
			assertThat(harness.outcomes.drainSince(0L).size, name = "refusals reported at D").isEqualTo(1)
			assertThat(driver.cycle(), name = "O = D").isFalse()
			harness.step()
			assertThat(driver.cycle(), name = "O = D + 1").isTrue()
			assertThat(harness.gate().forcedOpenings, name = "forced openings").isEqualTo(0L)
		}
	}

	@Test
	fun `a batch whose routing fails is settled only once its refusals are published`() {
		lateinit var harness: RoutingHarness
		var settledInHook = -1L
		val hooks =
			object : RoutingThreadHooks {
				override fun beforeTranslate(batch: HighLevelCycleBatch) {
					settledInHook = harness.pipeline.routingThread.settledCycleId
					throw IllegalStateException("routing failure")
				}
			}
		harness = RoutingHarness(hooks)
		harness.use {
			val batch = checkNotNull(harness.handOver("T1"))
			val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RoutingHarness.AWAIT_SECONDS)
			while (harness.pipeline.routingThread.settledCycleId < batch.cycleId) {
				check(System.nanoTime() < deadline) { "cycle ${batch.cycleId} was never settled" }
				Thread.sleep(1)
			}

			assertThat(settledInHook, name = "settled before the failure").isEqualTo(0L)
			assertThat(harness.pipeline.ledger.pendingRefusals(), name = "refusals published").isEqualTo(1)
		}
	}

	@Test
	fun `a failing plan that emitted before it threw holds the next cycle back too`() {
		RoutingHarness().use { harness ->
			cycles =
				listOf({
					harness.pipeline.handOff.postAll(listOf(HighLevelCommand.ApproveTrain("T1")), ActionAuthor.LLM, "tool")
					throw IllegalStateException("model failure")
				})
			val driver = driver(harness)
			harness.step()
			assertThat(runCatching { driver.cycle() }.isFailure, name = "failed cycle").isTrue()
			check(harness.awaitPosted())
			harness.step()

			assertThat(driver.cycle(), name = "O = D").isFalse()
			harness.step()
			assertThat(driver.cycle(), name = "O = D + 1").isTrue()
		}
	}

	@Test
	fun `a cycle that posted only an emergency holds the next cycle back until the step after its drain`() {
		RoutingHarness().use { harness ->
			cycles =
				listOf({
					harness.pipeline.handOff.claimEmergencyCycle()
					emptyList()
				})
			val driver = driver(harness)
			harness.step()
			assertThat(driver.cycle(), name = "emergency cycle").isTrue()

			harness.step()
			assertThat(driver.cycle(), name = "O = L + 1").isFalse()
			harness.step()
			assertThat(driver.cycle(), name = "O = L + 2").isTrue()
		}
	}

	private fun RoutingHarness.gate(): SettledPictureGate = pipeline.current.settledPicture
}
