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
import assertk.assertions.isNotInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.InlineCommandPipeline
import cz.vutbr.fit.interlockSim.command.InlineCycle
import cz.vutbr.fit.interlockSim.command.NetworkCommandExecutor
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.core.TrackOccupant
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteIds
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteRenewal
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import org.junit.jupiter.api.Test

/**
 * The kernel route renewal (Issue #1589 row (a), owner ruling R33; command-model ADR part 1b §1b.2): a renewal of a
 * live route by id ([DefaultNetworkActuatorPort.renewRouteById]) restarts the expiry clocks of its owner's whole
 * holding through the #1484 seam ([ExpiryClocks.restart]):
 *
 * - **C1**, the registration age of an un-entered holding (phase 1, `ReservationExpired.Kind.WHOLE_HOLDING`);
 * - **C2**, the stall clock of a standing train's tail ([TailStallTracker], phase 2);
 * - **C3**, the whole-holding clock of C1 when another train's request triggers the expiry (phase 1 only: the
 *   occupying-tail clock of phase 2 is pinned by the C2 test, in the loop-tick timeline that triggers it in production;
 *   ADR part 1b §1b.2, "C3 and the occupying-tail clock", Issue #1707).
 *
 * After a renewal at time t the automatic does not act before t + TTL and acts after it when nothing else happens.
 * A renewal changes no section, id, signal or switch; the route keeps the second it was set and counts one more
 * renewal. A renewal of a held train's route changes no clock; an unknown or dead id renews nothing, and a route an
 * automatic acted on stays dead. The C4/C5 clocks of the orphan sweeper read the same floor (row (b), in
 * `:dispatcher-agent`).
 *
 * On `vyhybna.xml`, eastbound `A -> B`; the loop tick runs every 2.0 simulated seconds.
 */
class RouteRenewalRestartsExpiryClocksTest : ReservationExpiryTestBase() {
	private class StandingTrain(
		override val name: String
	) : TrackOccupant {
		override fun distanceToSemaphore(): Double = 100.0

		override fun nextSemaphore(): OrientedPathSeparator? = null
	}

	private val clocks: ExpiryClocks get() = simulationContext.getRoutingServices().getExpiryClocks()

	private val port by lazy { DefaultNetworkActuatorPort(simulationContext) }

	/** The id of [trainId]'s only live route, as the snapshot shows it. */
	private fun routeIdOf(trainId: String): String =
		RouteIds.format(registry.heldRoutes().single { it.trainId == trainId }.id)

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

	/** Runs the ticks with one renewal at [RENEW_AT] and records whether [watched] is still held at each tick. */
	private fun heldTimelineWithRenewal(setUp: () -> List<DynamicTrackBlock>): Map<Double, Boolean> {
		lateinit var watched: List<DynamicTrackBlock>
		val heldAt = mutableMapOf<Double, Boolean>()
		atSimTimes(
			0.0 to { watched = setUp() },
			*ticks(
				TICK,
				RENEW_AT + TTL + 2 * TICK,
				mapOf(RENEW_AT to { assertThat(port.renewRouteById(routeIdOf(TRAIN)).clocksRestarted).isTrue() })
			).map { (at, step) -> at to { step().also { heldAt[currentSimulationTime()] = held(watched, TRAIN) } } }
				.toTypedArray()
		)
		return heldAt
	}

	@Test
	fun `C1 a renewed un-entered holding does not expire before a TTL after the renewal, and expires after it`() {
		val heldAt =
			heldTimelineWithRenewal {
				assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
			}

		assertThat(heldAt.filterKeys { it < RENEW_AT + TTL }.values.toSet(), name = "held until a TTL after the renewal")
			.isEqualTo(setOf(true))
		assertThat(heldAt.getValue(RENEW_AT + TTL + 2 * TICK), name = "expired after it").isFalse()
	}

	/**
	 * Also the pin of the occupying-tail clock (phase 2, [TailStallTracker]) for C3 (Issue #1707, design 2): the tail
	 * is judged in the timeline that triggers it in production, `expireStaleReservations()` at the top of every loop
	 * iteration, which [ticks] reproduces. A per-request trigger of another train is not a production trigger of the
	 * tail clock; the tracker applies the renewal floor lazily, at its next evaluation, and the C3 test below uses an
	 * un-entered holding on purpose, so it pins phase 1 only.
	 */
	@Test
	fun `C2 a renewed standing train keeps its tail until a TTL after the renewal, and loses it after`() {
		val heldAt =
			heldTimelineWithRenewal {
				val blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
				blocks.first().enter(StandingTrain(TRAIN))
				blocks.drop(1)
			}

		assertThat(heldAt.filterKeys { it < RENEW_AT + TTL }.values.toSet(), name = "tail held until a TTL after renewal")
			.isEqualTo(setOf(true))
		assertThat(heldAt.getValue(RENEW_AT + TTL + 2 * TICK), name = "tail expired after it").isFalse()
	}

	@Test
	fun `C3 another train's request does not expire a renewed holding before a TTL after the renewal`() {
		lateinit var blocks: List<DynamicTrackBlock>
		val results = mutableListOf<PathReservationService.ReservationResult>()

		atSimTimes(
			0.0 to {
				blocks = assertReservationSuccess(service.reservePath(TRAIN, inOut1, inOut2)).reservedBlocks
				// No proceed aspect at the head, so nothing is approach-locked.
				(blocks.first().reservedFrom as DynamicInOut).inSemaphore.signal = Signal.STOP
			},
			RENEW_AT to { port.renewRouteById(routeIdOf(TRAIN)) },
			// Past the TTL of the reservation, but before a TTL after the renewal: the request expires nothing.
			(TTL + 1.0) to { results += service.reservePath(OTHER, inOut1, inOut2) },
			(RENEW_AT + TTL - 1.0) to { results += service.reservePath(OTHER, inOut1, inOut2) },
			(RENEW_AT + TTL) to { results += service.reservePath(OTHER, inOut1, inOut2) }
		)

		assertThat(results[0]).isNotInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(results[1]).isNotInstanceOf<PathReservationService.ReservationResult.Success>()
		assertReservationSuccess(results[2])
		blocks.forEach { assertThat(registry.getOwner(it)).isEqualTo(OTHER) }
	}

	@Test
	fun `an unrenewed twin expires at the TTL`() {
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

		assertThat(heldAt.getValue(TTL + 2 * TICK), name = "expired by TTL + 2 ticks").isFalse()
	}

	@Test
	fun `a renewal changes no section, id, signal or switch, keeps the set second and counts one renewal`() {
		lateinit var before: RailwayState
		lateinit var after: RailwayState
		lateinit var renewal: RouteRenewal
		atSimTimes(
			SET_AT to { assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))) },
			RENEW_AT to {
				before = railwayState()
				renewal = port.renewRouteById(routeIdOf(TRAIN))
				after = railwayState()
			}
		)

		val route = registry.heldRoutes().single()
		assertThat(after).isEqualTo(before)
		assertThat(route.setAtSimTime, name = "set second").isEqualTo(SET_AT)
		assertThat(route.renewals, name = "renewals").isEqualTo(1)
		assertThat(renewal).isEqualTo(RouteRenewal(RouteIds.format(route.id), TRAIN, renewals = 1, clocksRestarted = true))
		assertThat(clocks.floor(TRAIN), name = "clocks restarted at the renewal").isEqualTo(RENEW_AT)
	}

	@Test
	fun `a second renewal counts two and keeps the set second`() {
		atSimTimes(
			SET_AT to { assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))) },
			RENEW_AT to { port.renewRouteById(routeIdOf(TRAIN)) },
			(RENEW_AT + TICK) to { port.renewRouteById(routeIdOf(TRAIN)) }
		)

		val route = registry.heldRoutes().single()
		assertThat(route.setAtSimTime).isEqualTo(SET_AT)
		assertThat(route.renewals).isEqualTo(2)
		assertThat(clocks.floor(TRAIN)).isEqualTo(RENEW_AT + TICK)
	}

	@Test
	fun `a renewal of a held train's route changes no clock`() {
		lateinit var renewal: RouteRenewal
		atSimTimes(
			0.0 to {
				assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B")))
				clocks.freeze(TRAIN)
			},
			RENEW_AT to { renewal = port.renewRouteById(routeIdOf(TRAIN)) }
		)

		assertThat(renewal.live, name = "carried out").isTrue()
		assertThat(renewal.clocksRestarted, name = "no clock restarted").isFalse()
		assertThat(clocks.floor(TRAIN), name = "no floor").isNull()
		assertThat(clocks.isFrozen(TRAIN), name = "still frozen").isTrue()
	}

	@Test
	fun `an unknown or malformed id renews nothing and changes no clock`() {
		lateinit var unknown: RouteRenewal
		lateinit var malformed: RouteRenewal
		atSimTimes(
			0.0 to { assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))) },
			RENEW_AT to {
				unknown = port.renewRouteById("R99")
				malformed = port.renewRouteById("route-1")
			}
		)

		assertThat(unknown).isEqualTo(RouteRenewal("R99"))
		assertThat(malformed).isEqualTo(RouteRenewal("route-1"))
		assertThat(unknown.live).isFalse()
		assertThat(clocks.floor(TRAIN)).isNull()
		assertThat(registry.heldRoutes().single().renewals).isEqualTo(0)
	}

	@Test
	fun `a route an automatic released is not revived by a renewal`() {
		lateinit var routeId: String
		lateinit var renewal: RouteRenewal
		atSimTimes(
			0.0 to {
				assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B")))
				routeId = routeIdOf(TRAIN)
			},
			*ticks(TICK, TTL + 2 * TICK),
			(TTL + 3 * TICK) to { renewal = port.renewRouteById(routeId) }
		)

		assertThat(expiredEvents().isNotEmpty(), name = "the expiry acted").isTrue()
		assertThat(registry.heldRoutes()).isEmpty()
		assertThat(renewal.live).isFalse()
		assertThat(clocks.floor(TRAIN)).isNull()
	}

	/**
	 * The owner row through the whole inline pipeline (traffic-simulation-expert ruling on #1589, option B): a
	 * `renew_route` of a live route whose owner the snapshot shows neither active nor queued is refused
	 * `TRAIN_ALREADY_EXITED` at N, so nothing reaches the port: no renewal is counted and no clock restarts.
	 */
	@Test
	fun `a renew_route of a route whose owner is no longer in the run changes no clock`() {
		lateinit var cycle: InlineCycle
		atSimTimes(
			0.0 to { assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))) },
			RENEW_AT to {
				val routes =
					registry.heldRoutes().map {
						RouteReading(RouteIds.format(it.id), it.trainId, "A", "B", listOf("x"), entered = false)
					}
				val planning =
					DispatchLoopSnapshot(
						queuedTrains = emptyList(),
						innerBlockInputs = emptyList(),
						outerBlockInputs = emptyList(),
						tick = 3L,
						snapshot = SimulationSnapshot(RENEW_AT, emptyList(), emptyList(), emptyList(), emptyList(), routes = routes)
					)
				cycle =
					InlineCommandPipeline(RouteTable.EMPTY, NetworkCommandExecutor(port, {})).run(
						planning,
						listOf(HighLevelCommand.RenewRoute(routeIdOf(TRAIN))),
						ActionAuthor.LLM,
						cycleId = 1L
					)
			}
		)

		assertThat(
			cycle.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.TRAIN_ALREADY_EXITED)
		assertThat(cycle.commits).isEmpty()
		assertThat(registry.heldRoutes().single().renewals).isEqualTo(0)
		assertThat(clocks.floor(TRAIN)).isNull()
	}

	@Test
	fun `a renewal result is live only when it names the owner`() {
		assertThat(RouteRenewal("R1").live).isFalse()
		assertThat(RouteRenewal("R1", TRAIN, renewals = 1, clocksRestarted = false).live).isTrue()
	}

	/** Every route record without its counters, every block's state and owner, every signal and every switch. */
	private data class RailwayState(
		val routes: List<String>,
		val blocks: List<String>,
		val signals: List<String>,
		val switches: List<String>
	)

	private fun railwayState(): RailwayState =
		RailwayState(
			routes =
				registry.heldRoutes().map {
					"R${it.id} ${it.trainId} ${it.from} ${it.to} ${it.blocks} entered=${it.entered} set=${it.setAtSimTime}"
				},
			blocks = registry.getBlocks(TRAIN).map { "$it ${it.getState()} ${registry.getOwner(it)}" },
			signals = simulationContext.cellsOfType<DynamicRailSemaphore>().map { "${it.name}=${it.signal}" },
			switches = simulationContext.cellsOfType<DynamicRailSwitch>().map { "${it.name}=${it.conf} ${it.locked}" }
		)

	private companion object {
		const val TRAIN = "train1"
		const val OTHER = "train2"
		const val TICK = 2.0
		const val SET_AT = 4.0

		/** Just before one TTL: an unrenewed holding would expire soon after. */
		val RENEW_AT = TTL - 2 * TICK
	}
}
