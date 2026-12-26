/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.EnvHoldWorld
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import org.junit.jupiter.api.Test

/**
 * `HoldStopsExpiryClocksTest` (command-model ADR part 2 §2.5, RCE 1b; Issue #1484 row (a), ruling C1), the two
 * kernel clocks: while a hold is live on a train ([ExpiryClocks.freeze]), neither the registration age of its
 * un-entered holding (phase 1) nor the stall clock of its tail (phase 2, [TailStallTracker]) runs; at the end of the
 * hold ([ExpiryClocks.thaw]) both restart from zero, so the holding expires a full TTL after the end of the hold,
 * not at once. The third clock, the orphan sweeper's, is pinned in `:dispatcher-agent`
 * (`OrphanReservationSweeperHoldClockTest`).
 *
 * On `vyhybna.xml`, eastbound `A -> B`; the loop tick runs every 2.0 simulated seconds.
 */
class HoldStopsExpiryClocksTest : ReservationExpiryTestBase() {
	private class StandingTrain(
		override val name: String
	) : TrackOccupant {
		override fun distanceToSemaphore(): Double = 100.0

		override fun nextSemaphore(): OrientedPathSeparator? = null
	}

	private val clocks: ExpiryClocks get() = simulationContext.getRoutingServices().getExpiryClocks()

	/** The loop tick every 2.0 s from [from] through [until], each step running [extra] for its time first. */
	private fun ticks(
		from: Double,
		until: Double,
		extra: Map<Double, () -> Unit> = emptyMap()
	): Array<Pair<Double, () -> Unit>> =
		generateSequence(from) { it + TICK }
			.takeWhile { it <= until }
			.map { at ->
				at to {
					extra[at]?.invoke()
					service.expireStaleReservations()
					Unit
				}
			}.toList()
			.toTypedArray()

	private fun held(
		blocks: List<DynamicTrackBlock>,
		trainId: String
	): Boolean = blocks.all { it.getState() != TrackFacility.State.FREE && registry.getOwner(it) == trainId }

	@Test
	fun `a held un-entered holding does not expire, and expires a TTL after the hold ends`() {
		lateinit var blocks: List<DynamicTrackBlock>
		val heldAt = mutableMapOf<Double, Boolean>()
		val record = { heldAt[currentSimulationTime()] = held(blocks, TRAIN) }

		atSimTimes(
			0.0 to {
				blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
				clocks.freeze(TRAIN)
			},
			*ticks(
				TICK,
				THAW_AT + TTL + 2 * TICK,
				mapOf(THAW_AT to { clocks.thaw(TRAIN, currentSimulationTime()) })
			).map { (at, step) -> at to { step().also { record() } } }.toTypedArray()
		)

		assertThat(heldAt.filterKeys { it < THAW_AT + TTL }.values.toSet(), name = "held until a TTL after the thaw")
			.isEqualTo(setOf(true))
		assertThat(heldAt.getValue(THAW_AT + TTL + 2 * TICK), name = "expired after it").isEqualTo(false)
	}

	@Test
	fun `a held train standing on its route keeps its tail, which expires a TTL after the hold ends`() {
		lateinit var tail: List<DynamicTrackBlock>
		val heldAt = mutableMapOf<Double, Boolean>()
		val record = { heldAt[currentSimulationTime()] = held(tail, TRAIN) }

		atSimTimes(
			0.0 to {
				val blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
				blocks.first().enter(StandingTrain(TRAIN))
				tail = blocks.drop(1)
				clocks.freeze(TRAIN)
			},
			*ticks(
				TICK,
				THAW_AT + TTL + 2 * TICK,
				mapOf(THAW_AT to { clocks.thaw(TRAIN, currentSimulationTime()) })
			).map { (at, step) -> at to { step().also { record() } } }.toTypedArray()
		)

		assertThat(heldAt.filterKeys { it < THAW_AT + TTL }.values.toSet(), name = "tail held until a TTL after the thaw")
			.isEqualTo(setOf(true))
		assertThat(heldAt.getValue(THAW_AT + TTL + 2 * TICK), name = "tail expired after it").isEqualTo(false)
	}

	@Test
	fun `an unheld twin expires at the TTL`() {
		lateinit var blocks: List<DynamicTrackBlock>
		val heldAt = mutableMapOf<Double, Boolean>()

		atSimTimes(
			0.0 to {
				blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
			},
			*ticks(TICK, TTL + 2 * TICK)
				.map { (at, step) -> at to { step().also { heldAt[at] = held(blocks, TRAIN) } } }
				.toTypedArray()
		)

		assertThat(heldAt.filterValues { !it }.keys, name = "expired by TTL + 2 ticks").isNotEmpty()
		assertThat(heldAt.filterKeys { it < TTL }.filterValues { !it }.keys, name = "nothing before the TTL").isEmpty()
	}

	/**
	 * F2 of the #1610 review: simulated time restarts at 0 on every run of one context (a GUI Stop and Start), so the
	 * floor a hold left in run 1 must not outlive it. Run 1 holds [TRAIN] and thaws it late; the run end
	 * ([DefaultTrainLifecyclePort.forgetRun], what `RunEnded` calls) clears the clocks; run 2's holding of a train
	 * with the same name expires at the TTL, as an unheld twin does. A floor left at the run-1 thaw time would keep it
	 * past [THAW_AT] + TTL of run 2.
	 */
	@Test
	fun `a stopped and started context expires a holding of a train held in the previous run at the TTL`() {
		val world = EnvHoldWorld(simulationContext, { emptyList() }, DefaultNetworkActuatorPort(simulationContext))
		val port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
		atSimTimes(
			0.0 to { world.freezeClocks(TRAIN) },
			THAW_AT to { world.thawClocks(TRAIN) }
		)
		port.forgetRun()
		assertThat(clocks.floor(TRAIN), name = "no floor after the run end").isNull()
		assertThat(clocks.isFrozen(TRAIN), name = "nothing frozen after the run end").isFalse()

		lateinit var blocks: List<DynamicTrackBlock>
		val heldAt = mutableMapOf<Double, Boolean>()
		atSimTimes(
			0.0 to {
				blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
			},
			*ticks(TICK, TTL + 2 * TICK)
				.map { (at, step) -> at to { step().also { heldAt[at] = held(blocks, TRAIN) } } }
				.toTypedArray()
		)

		assertThat(heldAt.filterValues { !it }.keys, name = "run 2 expired by TTL + 2 ticks").isNotEmpty()
	}

	private companion object {
		const val TRAIN = "train1"
		const val TICK = 2.0

		/** Well past one TTL of hold, so an unfrozen clock would have expired the holding by then. */
		val THAW_AT = 2 * TTL + 2 * TICK
	}
}
