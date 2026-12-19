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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.ClearedSignalLedger
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.context.navigation.RouteSignalConfigurator
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.Track
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * Issue #1578: a hold release clears its signal by the one rule the route-setting code uses for a semaphore inside
 * a route (`RouteSignalConfigurator.configureIntermediateSemaphores`), the strict facing check included.
 *
 * On the example stations the two rules never differ (see [HoldReleaseAspectEqualsRouteSettingTest]): the block a
 * hold release checks always bounds the signal, so the facing lookup always resolves. They differ only when the
 * lookup cannot resolve: the route-setting rule does not clear the signal then (the failure propagates), while the
 * tolerant route-START check fails open and clears it. This case shows that difference on `vyhybna.xml`, with an
 * environment whose facing lookup for `doB1` fails, and pins the hold release to the route-setting side.
 *
 * The hold release runs on the simulation thread (`evaluateHolds`), so it fails closed instead of propagating the
 * failure: it reports no proceed aspect and the signal stays at STOP; the run goes on.
 */
@DisplayName("Issue #1578 — a hold release uses the route-setting facing rule")
class HoldReleaseFacingRuleTest : PathReservationServiceTestBase() {
	/** Forwards everything to [real], except that the facing lookup of [unresolved] fails. */
	private class UnresolvedFacingContext(
		private val real: SimulationContext,
		private val unresolved: DynamicRailSemaphore
	) : SimulationContext by real {
		override fun getSegment(
			separator: DynamicPathSeparator,
			track: Track?,
			secondEndTrack: Track?
		): Cell.Segment? {
			check(separator !== unresolved) { "injected: the facing of ${unresolved.name} cannot be resolved" }
			return real.getSegment(separator, track, secondEndTrack)
		}
	}

	@Test
	fun `an unresolved facing leaves the signal at STOP in route setting and, without throwing, in a hold release`() {
		val signal = findSemaphoreByName(SIGNAL)
		val blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
		val unresolved = UnresolvedFacingContext(simulationContext, signal)
		val actuator = DefaultNetworkActuatorPort(simulationContext)
		actuator.setSignalAspect(SIGNAL, Signal.STOP, TRAIN)

		val configurator = RouteSignalConfigurator(unresolved, ClearedSignalLedger())
		assertFailure { configurator.configureIntermediateSemaphores(TRAIN, blocks, blocks.toSet()) }
			.isInstanceOf<IllegalStateException>()
		assertThat(signal.signal, name = "route setting leaves the signal at STOP").isEqualTo(Signal.STOP)

		val world = EnvHoldWorld(unresolved, { emptyList() }, actuator)
		assertThat(world.reclearForRoute(TRAIN, SIGNAL), name = "a hold release fails closed").isFalse()
		assertThat(signal.signal, name = "a hold release leaves the signal at STOP").isEqualTo(Signal.STOP)
	}

	/**
	 * Process control propagates out of the fail-closed rule (Issue #1578 review): a cancellation is kDisco's
	 * process control ([cz.vutbr.fit.interlockSim.context.rethrowProcessControl]), so the very instance the
	 * facing lookup threw leaves [HoldWorld.reclearForRoute] instead of converting to `false`; the signal stays
	 * at STOP.
	 */
	@Test
	fun `a cancelling facing lookup is rethrown as process control and the signal stays at STOP`() {
		val signal = findSemaphoreByName(SIGNAL)
		val blocks = assertReservationSuccess(service.reservePath(TRAIN, inOutNamed("A"), inOutNamed("B"))).reservedBlocks
		val cancellation = CancellationException("cancellation injected by the test")
		val cancelling =
			object : SimulationContext by simulationContext {
				override fun getSegment(
					separator: DynamicPathSeparator,
					track: Track?,
					secondEndTrack: Track?
				): Cell.Segment? = throw cancellation
			}
		val actuator = DefaultNetworkActuatorPort(simulationContext)
		actuator.setSignalAspect(SIGNAL, Signal.STOP, TRAIN)

		val world = EnvHoldWorld(cancelling, { emptyList() }, actuator)
		assertFailure { world.reclearForRoute(TRAIN, SIGNAL) }.isInstanceOf<CancellationException>()
		assertThat(signal.signal, name = "the signal stays at STOP").isEqualTo(Signal.STOP)
	}

	private companion object {
		const val TRAIN = "T1"

		/** A semaphore inside the `A -> B` main line that faces the movement. */
		const val SIGNAL = "doB1"
	}
}
