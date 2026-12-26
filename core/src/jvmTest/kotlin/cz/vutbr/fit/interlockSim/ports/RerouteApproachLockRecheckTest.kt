/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PlannedRoute
import cz.vutbr.fit.interlockSim.context.navigation.PlannedSection
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.testutil.DRAINED_AT_TICK
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.PLANNED_AT_TICK
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.preconditionFromTwin
import cz.vutbr.fit.interlockSim.testutil.separatorNamed
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * `reroute` under approach locking (*přibližovací závěr*; Issue #1639, traffic-simulation-expert ruling round 2,
 * 2026-12-12), at the kernel the drain hands the replacement to: the released route's start signal is at STOP and
 * the sections the approach lock keeps stay reserved. In the same drain the replacement ([RouteRecheck.replacesRouteId]
 * set, [PlannedRoute.sectionsMustBeFree]) is granted only if it needs none of those sections; otherwise it is
 * refused at D with the locked section as the conflict, and nothing is set later by itself. A replacement always
 * starts at the released route's origin; after a release that went through (its head signal at STOP, nothing kept)
 * it is granted under the same strict FREE rule (KTL review B6).
 */
@Tag("integration-test")
class RerouteApproachLockRecheckTest : KoinTestBase() {
	@Test
	fun `a replacement that needs a section the approach lock holds is refused at D with that section`() {
		// vyhybna: zA -> doB1 lit zA, so its release keeps the whole route in the approach lock; the replacement
		// zA -> doB2 starts on the same first section.
		val precondition = preconditionFromTwin(loadVyhybnaContext().tracked(), TRAIN, "zA", "doB2")
		val context = loadVyhybnaContext().tracked()
		context
			.getRoutingServices()
			.getPathReservationService()
			.reservePath(TRAIN, separatorNamed(context, "zA"), separatorNamed(context, "doB1"))
		val port = DefaultNetworkActuatorPort(context)
		assertThat(port.releaseRouteDetailed(TRAIN).deferredBlockIds, name = "the approach lock keeps the route")
			.isNotEmpty()

		val result =
			port.requestRoute(TRAIN, "zA", "doB2", RouteRecheck(precondition, DRAINED_AT_TICK, replacesRouteId = "R1"))

		assertThat(result).isInstanceOf<RouteRequestResult.PreconditionChanged>()
		val denial = (result as RouteRequestResult.PreconditionChanged).denial as Denial.PreconditionChanged
		val first = precondition.sectionIds.first()
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.SECTION, first, holder = TRAIN))
		assertThat(denial.detail).isEqualTo(
			"Precondition changed between tick $PLANNED_AT_TICK and tick $DRAINED_AT_TICK: section $first stays in " +
				"the approach lock of the released route"
		)
		val held = context.scope.get<PathReservationRegistry>().getBlocks(TRAIN)
		assertThat(held.size, name = "the locked sections stay reserved, nothing else").isEqualTo(3)
	}

	@Test
	fun `a replacement from the released route's origin after a release that went through is granted`() {
		// A -100 m- Sem -100 m- B: a reroute's replacement always starts where the released route started
		// (`unentered.fromName`). With the head signal at STOP the release goes through, nothing stays in the
		// approach lock, and the replacement from A over the same sections is granted under the strict FREE rule.
		val network = TestTopologies.linearPathWithSemaphoreNetwork()
		val context = network.context.tracked()
		val service = context.getRoutingServices().getPathReservationService()
		val reserved =
			service.reservePath(TRAIN, separatorNamed(context, "A"), separatorNamed(context, "B"))
				as PathReservationService.ReservationResult.Success
		val blocks = reserved.reservedBlocks
		val headSignal = startSignalOf(blocks.first())
		headSignal.signal = Signal.STOP
		val release = DefaultNetworkActuatorPort(context).releaseRouteDetailed(TRAIN)
		assertThat(release.deferredBlockIds, name = "nothing stays in the approach lock").isEmpty()
		assertThat(blocks.map { it.getState() }.distinct(), name = "the released sections")
			.containsExactly(TrackFacility.State.FREE)
		assertThat(headSignal.signal, name = "the head signal").isEqualTo(Signal.STOP)
		val sectionIds = sectionIdsOf(context)
		val planned =
			PlannedRoute(
				snapshotTick = PLANNED_AT_TICK,
				drainTick = DRAINED_AT_TICK,
				routeKey = "A-B",
				fromName = "A",
				sections = blocks.map { PlannedSection(sectionIds.getValue(it), it) },
				switches = emptyList(),
				sectionsMustBeFree = true
			)

		val result =
			service.reservePlannedPath(TRAIN, separatorNamed(context, "A"), separatorNamed(context, "B"), planned)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(blocks.map { it.trainName }.distinct(), name = "the replacement's sections").containsExactly(TRAIN)
	}

	@Test
	fun `a replacement through the port is granted after a release that went through`() {
		// vyhybna, the drain's own path: zA -> doB1 released with its start signal at STOP (no approach lock), then
		// the replacement zA -> doB2 from the same origin as a RouteRecheck with replacesRouteId, the strict FREE rule.
		val precondition = preconditionFromTwin(loadVyhybnaContext().tracked(), TRAIN, "zA", "doB2")
		val context = loadVyhybnaContext().tracked()
		val reserved =
			context
				.getRoutingServices()
				.getPathReservationService()
				.reservePath(TRAIN, separatorNamed(context, "zA"), separatorNamed(context, "doB1"))
				as PathReservationService.ReservationResult.Success
		val headSignal = startSignalOf(reserved.reservedBlocks.first())
		headSignal.signal = Signal.STOP
		val port = DefaultNetworkActuatorPort(context)
		assertThat(port.releaseRouteDetailed(TRAIN).deferredBlockIds, name = "the release went through").isEmpty()
		assertThat(headSignal.signal, name = "the head signal").isEqualTo(Signal.STOP)

		val result =
			port.requestRoute(TRAIN, "zA", "doB2", RouteRecheck(precondition, DRAINED_AT_TICK, replacesRouteId = "R1"))

		assertThat(result).isInstanceOf<RouteRequestResult.Reserved>()
	}

	/** The signal that authorises entry to [block], the first block of a route: its own or its InOut's. */
	private fun startSignalOf(block: DynamicTrackBlock): DynamicRailSemaphore =
		when (val from = block.reservedFrom) {
			is DynamicInOut -> from.inSemaphore
			is DynamicRailSemaphore -> from
			else -> error("The route's first block starts at $from, no signal")
		}

	private companion object {
		const val TRAIN = "T"
	}
}
