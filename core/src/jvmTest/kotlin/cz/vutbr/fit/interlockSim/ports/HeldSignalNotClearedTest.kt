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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.HeldSignalMarks
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.cells.forSpeed
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.toSimulationContext
import cz.vutbr.fit.interlockSim.util.Point
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The held signal on a live context (Issue #1484 row (a), rulings H1 and H3): while the hold of `T1` at `S` is live,
 * a route set through `S` is granted and `S` stays at STOP; at the end `S` gets its aspect by the route rule when
 * that route is still set, and stays at STOP when it was cancelled. The mark goes at every end, the exit of the
 * held train and the run end included.
 *
 * The network of `TrainLifecyclePortReleaseRouteTest`: `A —130 m— S —120 m— W`, the switch `W` leading on to `B`
 * and `C`. `T1` holds only the approach `A → S`, so `S` shows STOP when the hold is installed. Only two reads are
 * stubbed (whether `T1` is active, and its hold signal `S`); the blocks, the reserved paths, the signal writes, the
 * ledger and its marks are the context's.
 */
class HeldSignalNotClearedTest : PathReservationServiceTestBase() {
	private lateinit var port: DefaultTrainLifecyclePort
	private lateinit var marks: HeldSignalMarks
	private lateinit var signal: DynamicRailSemaphore
	private var heldTrainActive = true

	override fun loadTestContext(): DefaultSimulationContext {
		val editing = DefaultEditingContext(60, 50)
		val a = InOut("A", false, Cell.SpatialType.HORIZONTAL)
		val s = RailSemaphore(SIGNAL, false, Cell.SpatialType.HORIZONTAL)
		val w = RailSwitch("W", Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)
		val b = InOut("B", true, Cell.SpatialType.HORIZONTAL)
		val c = InOut("C", true, Cell.SpatialType.HORIZONTAL)
		editing.putCell(Point(5, 30), a)
		editing.putCell(Point(18, 30), s)
		editing.putCell(Point(30, 30), w)
		editing.putCell(Point(55, 30), b)
		editing.putCell(Point(50, 40), c)
		editing.joinCells(Point(5, 30), Point(18, 30), SimpleTrackBlock(a, s, 130.0, 30.0))
		editing.joinCells(Point(18, 30), Point(30, 30), SimpleTrackBlock(s, w, 120.0, S_TO_SWITCH_MPS))
		editing.joinCells(Point(30, 30), Point(55, 30), SimpleTrackBlock(w, b, 250.0, 30.0))
		editing.joinCells(Point(30, 30), Point(50, 40), SimpleTrackBlock(w, c, 180.0, 12.0))
		return editing.use { toSimulationContext(it) }
	}

	override val expectedInOutCount: Int = 3

	@BeforeEach
	fun holdAtTheEndOfTheApproach() {
		val envWorld = EnvHoldWorld(environment, { emptyList() }, DefaultNetworkActuatorPort(environment))
		val world =
			object : HoldWorld by envWorld {
				override fun isActive(train: String): Boolean = train == HELD_TRAIN && heldTrainActive

				override fun holdSignalOf(train: String): String? = SIGNAL.takeIf { isActive(train) }
			}
		port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
		marks = environment.getRoutingServices().getHeldSignalMarks()
		signal = findSemaphoreByName(SIGNAL)
		assertReservationSuccess(service.reservePath(HELD_TRAIN, inOutNamed("A"), signal))
		assertThat(signal.signal, name = "S at the end of the approach").isEqualTo(Signal.STOP)
		assertThat(port.hold(HELD_TRAIN, HoldRelease.OnRelease)).isEqualTo(HoldOutcome.Accepted)
	}

	private fun setContinuation(): Long =
		checkNotNull(assertReservationSuccess(service.reservePath(HELD_TRAIN, signal, inOutNamed("B"))).routeId)

	@Test
	fun `a route set through the held signal is granted and the signal stays at STOP`() {
		setContinuation()

		assertThat(signal.signal).isEqualTo(Signal.STOP)
		assertThat(marks.isHeldSignal(signal)).isTrue()
	}

	@Test
	fun `a route set during the hold clears the signal by the route rule at the end`() {
		setContinuation()

		port.releaseHold(HELD_TRAIN)

		assertThat(signal.signal).isEqualTo(ROUTE_ASPECT)
		assertThat(service.signalClearedFor(signal)).isEqualTo(HELD_TRAIN)
		assertThat(marks.isHeldSignal(signal)).isFalse()
	}

	@Test
	fun `a route set and cancelled during the hold leaves the signal at STOP at the end`() {
		service.releaseRouteChain(setContinuation())

		port.releaseHold(HELD_TRAIN)

		assertThat(signal.signal).isEqualTo(Signal.STOP)
		assertThat(marks.isHeldSignal(signal)).isFalse()
	}

	@Test
	fun `the exit of the held train unmarks its signal`() {
		heldTrainActive = false

		port.evaluateHolds()

		assertThat(marks.isHeldSignal(signal)).isFalse()
		assertThat(environment.getRoutingServices().getExpiryClocks().isFrozen(HELD_TRAIN)).isFalse()
	}

	@Test
	fun `the run end unmarks the signal and thaws the clocks`() {
		assertThat(environment.getRoutingServices().getExpiryClocks().isFrozen(HELD_TRAIN)).isTrue()

		port.forgetRun()

		assertThat(marks.isHeldSignal(signal)).isFalse()
		assertThat(environment.getRoutingServices().getExpiryClocks().isFrozen(HELD_TRAIN)).isFalse()
	}

	private companion object {
		const val HELD_TRAIN = "T1"
		const val SIGNAL = "S"

		/** The speed limit of the block `S — W`, m/s. */
		const val S_TO_SWITCH_MPS = 12.0

		/** What the route-setting rule clears `S` to: the speed limit of `S — W`. */
		val ROUTE_ASPECT: Signal = forSpeed(S_TO_SWITCH_MPS)
	}
}
