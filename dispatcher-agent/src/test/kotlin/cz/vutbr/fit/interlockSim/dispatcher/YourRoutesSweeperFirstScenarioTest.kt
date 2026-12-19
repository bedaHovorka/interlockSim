/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptBudget
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesBlock
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.LiftedStackFixture
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The YOUR ROUTES `expires_in_s` follows the clock that acts first (Issue #1249, agent-architect ruling D3): on a
 * running `shuntingLoop` (`vyhybna.xml`), a route `A -> B` is planted at 0 for a queued owner. The orphan sweeper sees
 * its owner standing on the route's first block and holding the rest (its C5 branch), with a threshold below the
 * kernel's 60 s TTL, so the sweeper acts before the kernel's clock: the case where a kernel-only `expires_in_s` would
 * overstate the time left.
 *
 * At every control step, before the sweep, the block is rendered from the published snapshot and the sweeper's
 * deadline, as the LLM would read it. The shown `expires_in_s` reaches 0 no later than the sweeper's counted act, and
 * from the second step on (the sweeper's clock is only known after its first sweep) it never promises more time than
 * is left.
 */
class YourRoutesSweeperFirstScenarioTest : DispatcherKoinTestBase() {
	private fun plantedContext(): DefaultSimulationContext {
		val context = LiftedStackFixture().loadShuntingLoopContext().tracked()
		val inOuts = context.getInOuts()
		val planted =
			context.getRoutingServices().getPathReservationService().reservePath(
				OWNER,
				context.toDynamic(inOuts.single { it.name == "A" }),
				context.toDynamic(inOuts.single { it.name == "B" })
			)
		assertThat(planted, name = "planted route").isInstanceOf<PathReservationService.ReservationResult.Success>()
		return context
	}

	/** [real]'s snapshot with the owner's first held block shown OCCUPIED: the sweeper's view of a standing train. */
	private fun standing(real: DefaultNetworkPerceptionPort): NetworkPerceptionPort =
		object : NetworkPerceptionPort by real {
			override fun snapshot(): SimulationSnapshot {
				val snapshot = real.snapshot()
				val head = snapshot.blocks.firstOrNull { it.trainId == OWNER } ?: return snapshot
				return snapshot.copy(
					blocks = snapshot.blocks.map { if (it == head) it.copy(state = TrackFacility.State.OCCUPIED) else it }
				)
			}
		}

	@Test
	fun `the shown expires_in_s reaches 0 no later than the sweeper's act`() {
		val context = plantedContext()
		val loop = ShuntingLoop(context, END_TIME)
		val real = DefaultNetworkPerceptionPort(context, loop::getApprovedTrains)
		val queue = mockk<DispatchLoopSensorPort>()
		every { queue.getQueuedTrains() } returns listOf(QueuedTrainObservation(OWNER, "B", "A"))
		val sweeper =
			OrphanReservationSweeper(
				perceptionPort = standing(real),
				dispatchLoopSensorPort = queue,
				actuatorPort = DefaultNetworkActuatorPort(context),
				staleAfterSimSeconds = THRESHOLD,
				partialReleaser = { _, blockIds -> TailRelease(blockIds) },
				expiryClocks = context.getRoutingServices().getExpiryClocks()
			)
		val block = YourRoutesBlock(warningLeadSimSeconds = null, extraDeadline = sweeper::deadlineOf)
		val shownAt = sortedMapOf<Double, Long>()
		var actedAt: Double? = null
		loop.snapshotCaptureHook = real::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				val now = currentSimulationTime()
				if (actedAt == null) {
					val observation =
						DispatchObservation(
							snapshot = real.captureSnapshot(),
							unapprovedTrains = queue.getQueuedTrains(),
							innerBlockInputs = emptyList(),
							outerBlockInputs = emptyList()
						)
					block
						.render(observation, PromptBudget(ToolSurface.V2), null)
						.lineSequence()
						.firstOrNull { it.startsWith("- R") }
						?.let { shownAt[now] = it.substringAfter("expires_in_s=").substringBefore(",").toLong() }
					sweeper.sweep()
					if (sweeper.partialReleaseCount > 0) actedAt = now
				}
			}
		context.setMainProcess(loop)
		context.run()

		val acted = checkNotNull(actedAt) { "the sweeper never acted" }
		assertThat(acted, name = "the sweeper acted before the kernel's TTL").isLessThan(KERNEL_TTL)
		assertThat(shownAt[acted], name = "expires_in_s shown at the act").isNotNull().isEqualTo(0L)
		val afterFirstSweep = shownAt.entries.drop(1).filter { it.key < acted }
		assertThat(afterFirstSweep.isNotEmpty(), name = "steps compared").isTrue()
		afterFirstSweep.forEach { (at, shown) ->
			assertThat(at + shown <= acted, name = "at $at: $shown s shown, the sweeper acts at $acted").isTrue()
		}
	}

	private companion object {
		const val OWNER = "Queued train"

		/** Below the kernel's 60 s reservation TTL, so the sweeper acts first. */
		const val THRESHOLD = 20.0

		const val KERNEL_TTL = 60.0
		const val END_TIME = 60L
	}
}
