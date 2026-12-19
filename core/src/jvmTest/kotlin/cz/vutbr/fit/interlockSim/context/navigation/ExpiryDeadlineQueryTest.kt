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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteIds
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import org.junit.jupiter.api.Test

/**
 * The expiry deadline of a train's holding (Issue #1249): the simulated second at which the kernel expiry
 * ([DefaultReservationExpiry], rows C1 and C2) acts on the holding when nothing else happens, read through
 * [RoutingServices.getExpiryDeadlineQuery]. The YOUR ROUTES block of the V2 cycle message shows it as `expires_in_s`.
 *
 * The deadline is the expiry clock: the holding is still held at the last loop tick before it and released at the
 * tick on it. A renewal moves it to a TTL after the renewal; a live hold stops it (`null`).
 *
 * On `vyhybna.xml`, eastbound `A -> B`; the loop tick runs every 2.0 simulated seconds.
 */
class ExpiryDeadlineQueryTest : ReservationExpiryTestBase() {
	private class StandingTrain(
		override val name: String
	) : TrackOccupant {
		override fun distanceToSemaphore(): Double = 100.0

		override fun nextSemaphore(): OrientedPathSeparator? = null
	}

	private val deadlines: ExpiryDeadlineQuery get() = simulationContext.getRoutingServices().getExpiryDeadlineQuery()

	private val clocks: ExpiryClocks get() = simulationContext.getRoutingServices().getExpiryClocks()

	private val port by lazy { DefaultNetworkActuatorPort(simulationContext) }

	private fun held(blocks: List<DynamicTrackBlock>): Boolean =
		blocks.all { it.getState() != TrackFacility.State.FREE && registry.getOwner(it) == TRAIN }

	/** Whether the kernel expiry has acted (row C1 or C2): it freed a block or set a signal to STOP. */
	private fun acted(): Boolean = expiry.wholeHoldingExpiryActs + expiry.tailExpiryActs > 0

	/**
	 * Runs [setUp] at [SET_AT], then the loop tick every [TICK] until two ticks past one TTL after [lastExtraAt],
	 * running [extra] first at its time. Returns the deadline read at [readAt] and, per tick, whether the
	 * watched blocks were still held after it with the expiry not yet acted.
	 */
	private fun timeline(
		readAt: Double,
		extra: Map<Double, () -> Unit> = emptyMap(),
		setUp: () -> List<DynamicTrackBlock>
	): Pair<Double?, Map<Double, Boolean>> {
		lateinit var watched: List<DynamicTrackBlock>
		var deadline: Double? = null
		val heldAt = sortedMapOf<Double, Boolean>()
		val until = (extra.keys.maxOrNull() ?: SET_AT) + TTL + 2 * TICK
		val ticks =
			generateSequence(SET_AT + TICK) { it + TICK }
				.takeWhile { it <= until }
				.map { at ->
					at to {
						extra[at]?.invoke()
						service.expireStaleReservations()
						if (at == readAt) deadline = deadlines.expiresAt(TRAIN)
						heldAt[currentSimulationTime()] = held(watched) && !acted()
					}
				}.toList()
		atSimTimes(SET_AT to { watched = setUp() }, *ticks.toTypedArray())
		return deadline to heldAt
	}

	/** The first tick at which the expiry acted or the watched blocks were no longer held. */
	private fun Map<Double, Boolean>.firstReleasedAt(): Double = entries.first { !it.value }.key

	@Test
	fun `C1 the deadline of an un-entered holding is its newest registration plus the TTL, and the expiry acts on it`() {
		val (deadline, heldAt) =
			timeline(readAt = SET_AT + 5 * TICK) {
				assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
			}

		assertThat(deadline, name = "deadline").isEqualTo(SET_AT + TTL)
		assertThat(heldAt.firstReleasedAt(), name = "the expiry acted on the deadline").isEqualTo(SET_AT + TTL)
	}

	@Test
	fun `C1 a renewal moves the deadline to a TTL after it`() {
		val renewAt = SET_AT + 10 * TICK
		val (deadline, heldAt) =
			timeline(
				readAt = renewAt + TICK,
				extra = mapOf(renewAt to { port.renewRouteById(routeIdOf()) })
			) {
				assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
			}

		assertThat(deadline, name = "deadline").isEqualTo(renewAt + TTL)
		assertThat(heldAt.firstReleasedAt(), name = "the expiry acted on the deadline").isEqualTo(renewAt + TTL)
	}

	@Test
	fun `C2 the deadline of a standing train's tail is its stall clock start plus the TTL, and the expiry acts on it`() {
		val (deadline, heldAt) =
			timeline(readAt = SET_AT + 5 * TICK) {
				val blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
				blocks.first().enter(StandingTrain(TRAIN))
				blocks.drop(1)
			}

		// The stall clock starts at the first loop tick that sees the standing train.
		assertThat(deadline, name = "deadline").isEqualTo(SET_AT + TICK + TTL)
		assertThat(heldAt.firstReleasedAt(), name = "the expiry acted on the deadline").isEqualTo(SET_AT + TICK + TTL)
	}

	@Test
	fun `a held train's clocks stand still, so its holding has no deadline`() {
		val (deadline, heldAt) =
			timeline(readAt = SET_AT + 5 * TICK) {
				clocks.freeze(TRAIN)
				assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
			}

		assertThat(deadline, name = "deadline").isNull()
		assertThat(heldAt.values.all { it }, name = "never expired").isTrue()
	}

	@Test
	fun `a train that holds nothing has no deadline`() {
		val (deadline, _) = timeline(readAt = SET_AT + TICK) { emptyList() }

		assertThat(deadline).isNull()
		assertThat(registry.getBlocks(TRAIN).isEmpty(), name = "holds nothing").isTrue()
		assertThat(ExpiryDeadlineQuery.NONE.expiresAt(TRAIN) != null).isFalse()
	}

	@Test
	fun `the published route reading carries the set second, the renewals and the owner's deadline`() {
		val renewAt = SET_AT + 10 * TICK
		lateinit var reading: RouteReading
		atSimTimes(
			SET_AT to { assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))) },
			renewAt to { port.renewRouteById(routeIdOf()) },
			(renewAt + TICK) to {
				service.expireStaleReservations()
				reading = DefaultNetworkPerceptionPort(simulationContext) { emptyList() }.captureSnapshot().routes.single()
			}
		)

		assertThat(reading.setAtSimTime, name = "set second").isEqualTo(SET_AT)
		assertThat(reading.renewals, name = "renewals").isEqualTo(1)
		assertThat(reading.expiresAtSimTime, name = "the owner's deadline").isEqualTo(renewAt + TTL)
	}

	private fun routeIdOf(): String = RouteIds.format(registry.heldRoutes().single { it.trainId == TRAIN }.id)

	private companion object {
		const val TRAIN = "train1"
		const val TICK = 2.0
		const val SET_AT = 4.0
	}
}
