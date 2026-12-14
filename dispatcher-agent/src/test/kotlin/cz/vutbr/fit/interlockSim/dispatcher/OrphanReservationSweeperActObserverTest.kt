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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.BlockOccupancyReading
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * The sweeper's act observer seam (Issue #1622, ruling F1 option A): one call per counted act of rows C4-C6, with
 * the owner, the row and the simulated time of the sweep, right after the counter; none for a deferral retry or a
 * release that changed nothing; a plain observer failure changes no counter; kDisco's process control passes.
 */
@DisplayName("OrphanReservationSweeper reports each counted act to its observer (Issue #1622)")
class OrphanReservationSweeperActObserverTest {
	private data class Act(
		val owner: String,
		val row: CountedAutomatic,
		val simTime: Double
	)

	private data class Tick(
		val simTime: Double,
		val blocks: List<BlockOccupancyReading>,
		val activeTrains: List<String> = emptyList()
	)

	private val actuatorPort =
		mockk<NetworkActuatorPort>(relaxed = true).apply {
			every { releaseRouteDetailed(any()) } returns RouteRelease(true, emptyList())
		}

	private fun reserved(
		blockId: String,
		owner: String
	) = BlockOccupancyReading(blockId = blockId, state = TrackFacility.State.RESERVED, trainId = owner)

	private fun occupied(
		blockId: String,
		owner: String
	) = BlockOccupancyReading(blockId = blockId, state = TrackFacility.State.OCCUPIED, trainId = owner)

	private fun sweepAll(
		ticks: List<Tick>,
		observer: SweepActObserver?,
		partialReleaser: PartialRouteReleaser? = null
	): OrphanReservationSweeper {
		val perceptionPort = mockk<NetworkPerceptionPort>()
		val sensorPort = mockk<DispatchLoopSensorPort>()
		every { sensorPort.getQueuedTrains() } returns emptyList()
		val sweeper =
			OrphanReservationSweeper(
				perceptionPort = perceptionPort,
				dispatchLoopSensorPort = sensorPort,
				actuatorPort = actuatorPort,
				partialReleaser = partialReleaser
			)
		observer?.let { sweeper.actObservers.install(it) }
		for (tick in ticks) {
			every { perceptionPort.snapshot() } returns
				SimulationSnapshot.EMPTY.copy(
					simTime = tick.simTime,
					blocks = tick.blocks,
					trainPositions =
						tick.activeTrains.map {
							TrainPositionReading(
								trainId = it,
								velocity = 0.0,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null
							)
						}
				)
			sweeper.sweep()
		}
		return sweeper
	}

	private fun recording(acts: MutableList<Act>) =
		SweepActObserver { owner, row, simTime ->
			acts +=
				Act(owner, row, simTime)
		}

	private val staleTicks: List<Tick>
		get() {
			val held = listOf(reserved("k1", "Train #1"), reserved("kA", "Train #1"))
			return listOf(
				Tick(0.0, held, listOf("Train #1")),
				Tick(70.0, held, listOf("Train #1")),
				Tick(72.0, listOf(reserved("k1", "Train #1")), listOf("Train #1"))
			)
		}

	@Test
	@DisplayName("a deferred stale release reports one C4 act at its first call")
	fun staleAct() {
		every { actuatorPort.releaseRouteDetailed("Train #1") } returnsMany
			listOf(RouteRelease(true, listOf("k1")), RouteRelease(true, emptyList()))
		val acts = mutableListOf<Act>()

		val sweeper = sweepAll(staleTicks, recording(acts))

		assertThat(acts).containsExactly(Act("Train #1", CountedAutomatic.SWEEP_STALE, 70.0))
		assertThat(sweeper.staleActCount).isEqualTo(1)
	}

	@Test
	@DisplayName("a phantom route retried until it is gone reports one C6 act")
	fun phantomAct() {
		every { actuatorPort.releaseRouteDetailed("Train #1") } returnsMany
			listOf(RouteRelease(true, listOf("kA")), RouteRelease(true, emptyList()))
		val acts = mutableListOf<Act>()

		val sweeper =
			sweepAll(
				listOf(
					Tick(10.0, listOf(reserved("k1", "Train #1"), reserved("kA", "Train #1")), listOf("Train #2")),
					Tick(11.0, listOf(reserved("kA", "Train #1")), listOf("Train #2")),
					Tick(12.0, emptyList(), listOf("Train #2"))
				),
				recording(acts)
			)

		assertThat(acts).containsExactly(Act("Train #1", CountedAutomatic.SWEEP_PHANTOM, 10.0))
		assertThat(sweeper.phantomActCount).isEqualTo(1)
	}

	@Test
	@DisplayName("a deferred tail release reports one C5 act on its deferring sweep")
	fun partialAct() {
		val outcomes = ArrayDeque(listOf(TailRelease(emptyList(), deferred = true), TailRelease(listOf("kB"))))
		val releaser = PartialRouteReleaser { _, _ -> outcomes.removeFirst() }
		val standing = listOf(occupied("kA", "Train #1"), reserved("kB", "Train #1"))
		val acts = mutableListOf<Act>()

		val sweeper =
			sweepAll(
				listOf(
					Tick(0.0, standing, listOf("Train #1")),
					Tick(70.0, standing, listOf("Train #1")),
					Tick(71.0, standing, listOf("Train #1"))
				),
				recording(acts),
				releaser
			)

		assertThat(acts).containsExactly(Act("Train #1", CountedAutomatic.SWEEP_PARTIAL, 70.0))
		assertThat(sweeper.partialActCount).isEqualTo(1)
	}

	@Test
	@DisplayName("a release that changed nothing reports no act")
	fun noStateChangeNoAct() {
		every { actuatorPort.releaseRouteDetailed("Train #1") } returns
			RouteRelease(true, listOf("k1"), changedState = false)
		val leftover = listOf(reserved("k1", "Train #1"))
		val acts = mutableListOf<Act>()

		sweepAll(listOf(Tick(10.0, leftover, listOf("Train #2")), Tick(11.0, leftover, listOf("Train #2"))), recording(acts))

		assertThat(acts).isEmpty()
	}

	@Test
	@DisplayName("the counters are the same with no observer and with a throwing one")
	fun countersUnchangedByObserver() {
		every { actuatorPort.releaseRouteDetailed("Train #1") } returnsMany
			listOf(RouteRelease(true, listOf("k1")), RouteRelease(true, emptyList()))
		val plain = sweepAll(staleTicks, observer = null)
		every { actuatorPort.releaseRouteDetailed("Train #1") } returnsMany
			listOf(RouteRelease(true, listOf("k1")), RouteRelease(true, emptyList()))

		val throwing = sweepAll(staleTicks, SweepActObserver { _, _, _ -> throw IllegalStateException("observer") })

		assertThat(throwing.staleActCount).isEqualTo(plain.staleActCount)
		assertThat(throwing.staleReleaseCount).isEqualTo(plain.staleReleaseCount)
		assertThat(plain.staleActCount).isEqualTo(1)
	}

	@Test
	@DisplayName("a cancellation thrown by the observer is not contained")
	fun cancellationPasses() {
		every { actuatorPort.releaseRouteDetailed("Train #1") } returns RouteRelease(true, emptyList())

		assertFailure {
			sweepAll(staleTicks, SweepActObserver { _, _, _ -> throw CancellationException("process control") })
		}.isInstanceOf<CancellationException>()
	}

	@Test
	@DisplayName("the slot takes one observer, and the same one again, but never a second")
	fun setOnce() {
		val slot = SweepActObservers()
		val observer = SweepActObserver { _, _, _ -> }
		slot.install(observer)
		slot.install(observer)

		assertFailure { slot.install { _, _, _ -> } }.isInstanceOf<IllegalStateException>()
	}

	@Test
	@DisplayName("once the run read the slot, it refuses a first observer but keeps the one it had")
	fun sealedByTheRun() {
		val empty = SweepActObservers()
		empty.observerForRun()
		assertFailure { empty.install { _, _, _ -> } }.isInstanceOf<IllegalStateException>()

		val slot = SweepActObservers()
		val observer = SweepActObserver { _, _, _ -> }
		slot.install(observer)
		slot.observerForRun()
		slot.install(observer)
	}
}
