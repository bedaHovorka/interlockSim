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
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.context.DefaultEditingContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.cells.forSpeed
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.FakeTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.toSimulationContext
import cz.vutbr.fit.interlockSim.util.Point
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * The end of a hold on a live context (Issue #1483, review finding C1): the hold signal S gets the aspect of
 * the route set through S NOW, never the aspect it showed at install.
 *
 * The network: `A —130 m— S —120 m— W`, where the switch `W` leads on to `B` (main, 250 m) and `C` (branch,
 * 180 m). The block `S — W` has a speed limit of [S_TO_SWITCH_MPS], so the route-setting rule clears `S` to
 * [ROUTE_ASPECT]. The held train `T1` holds the approach route `A → S` and the continuation `S → B`. Only two
 * reads are stubbed (`T1` is active, and the signal it is bound to: `S`, or `B` once it has passed `S`); the
 * blocks, the reserved paths, the signal writes and the cleared-signal ledger are the context's.
 */
@DisplayName("Issue #1483 — a hold's end clears the signal from the route set now")
class TrainLifecyclePortReleaseRouteTest : PathReservationServiceTestBase() {
	private lateinit var actuator: DefaultNetworkActuatorPort
	private lateinit var world: HoldWorld
	private lateinit var port: DefaultTrainLifecyclePort
	private lateinit var signal: DynamicRailSemaphore
	private var continuationRouteId: Long = 0L

	/** The signal the held train is bound to now (its hold signal); a train that passed S is bound to B. */
	private var boundTo: String = SIGNAL
	private lateinit var appender: ListAppender<ILoggingEvent>

	@BeforeEach
	fun captureLogs() {
		appender = ListAppender<ILoggingEvent>().also { it.start() }
		(LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger).addAppender(appender)
	}

	@AfterEach
	fun detachAppender() {
		(LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger).detachAppender(appender)
	}

	private fun warnings(): List<String> =
		appender.list.filter { it.level == Level.WARN && it.loggerName.endsWith("DefaultTrainLifecyclePort") }.map {
			it.formattedMessage
		}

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
	fun reserveApproachAndContinuation() {
		actuator = DefaultNetworkActuatorPort(environment)
		val envWorld = EnvHoldWorld(environment, { emptyList() }, actuator)
		world =
			object : HoldWorld by envWorld {
				override fun isActive(train: String): Boolean = train == HELD_TRAIN

				override fun holdSignalOf(train: String): String? = boundTo.takeIf { train == HELD_TRAIN }
			}
		port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
		signal = findSemaphoreByName(SIGNAL)
		assertReservationSuccess(service.reservePath(HELD_TRAIN, inOutNamed("A"), signal))
		continuationRouteId =
			checkNotNull(assertReservationSuccess(service.reservePath(HELD_TRAIN, signal, inOutNamed("B"))).routeId)
		assertThat(signal.signal, name = "the route-setting rule clears S for the continuation").isEqualTo(ROUTE_ASPECT)
	}

	private fun holdAndCancelContinuation() {
		assertThat(port.hold(HELD_TRAIN, HoldRelease.OnRelease)).isEqualTo(HoldOutcome.Accepted)
		assertThat(signal.signal, name = "held").isEqualTo(Signal.STOP)
		val release = service.releaseRouteChain(continuationRouteId)
		assertThat(release.release.deferred, name = "the continuation is freed at once").isEmpty()
		assertThat(release.release.released, name = "the continuation is freed").isNotEmpty()
	}

	@Test
	fun `an unchanged route gives the signal its route aspect back`() {
		port.hold(HELD_TRAIN, HoldRelease.OnRelease)

		assertThat(port.releaseHold(HELD_TRAIN)).isEqualTo(HoldOutcome.Accepted)

		assertThat(signal.signal).isEqualTo(ROUTE_ASPECT)
		assertThat(service.signalClearedFor(signal)).isEqualTo(HELD_TRAIN)
	}

	@Test
	fun `a cancelled continuation leaves the signal at STOP although the approach blocks are reserved`() {
		holdAndCancelContinuation()
		assertThat(world.hasRouteAhead(HELD_TRAIN), name = "the approach block A-S is still reserved").isTrue()

		port.releaseHold(HELD_TRAIN)

		assertThat(signal.signal).isEqualTo(Signal.STOP)
		assertThat(service.signalClearedFor(signal), name = "not recorded as cleared for the train").isNull()
		assertThat(warnings()).containsExactly(
			"The hold of train '$HELD_TRAIN' ended, but signal '$SIGNAL' stays at STOP: no reserved route of the " +
				"train starts at it any more"
		)
	}

	@Test
	fun `a hold that ends after the train passed the signal leaves it at STOP and records nothing`() {
		port.hold(HELD_TRAIN, HoldRelease.OnRelease)
		// The train runs past S during the hold (as after a re-clear by route-setting, the #1484 gap): its front is
		// on S - W, its tail still on A - S, and it is bound to the next signal, B. S went back to STOP behind it.
		val occupant = FakeTrackOccupant(HELD_TRAIN)
		blockBetween("A", SIGNAL).enter(occupant)
		blockBetween(SIGNAL, "W").enter(occupant)
		boundTo = "B"

		port.releaseHold(HELD_TRAIN)

		assertThat(signal.signal, name = "no proceed aspect behind the train's head").isEqualTo(Signal.STOP)
		assertThat(service.signalClearedFor(signal), name = "not recorded as cleared for the train").isNull()
		assertThat(warnings(), name = "a passed signal is not stranded").isEmpty()
	}

	@Test
	fun `a replacement diverging route gives the signal the aspect of the new route`() {
		// A stale proceed aspect at install: an attributed override to FREE over the route to B. In this model the
		// aspect at a route start comes from the first block beyond it, so the override is what makes "the aspect
		// before" differ from what the route-setting rule gives.
		assertThat(actuator.setSignalAspect(SIGNAL, Signal.FREE, HELD_TRAIN)).isTrue()
		holdAndCancelContinuation()
		val replacement = assertReservationSuccess(service.reservePath(HELD_TRAIN, signal, inOutNamed("C"))).reservedBlocks
		assertThat(replacement.any { inOutNamed("C") in it.ends() }, name = "the route runs over the branch to C").isTrue()
		// Route-setting cleared S itself; until #1484 keeps a held signal at STOP, the test puts it back.
		actuator.setSignalAspect(SIGNAL, Signal.STOP, HELD_TRAIN)

		port.releaseHold(HELD_TRAIN)

		assertThat(signal.signal, name = "the aspect of the route to C, not the stale FREE").isEqualTo(ROUTE_ASPECT)
		assertThat(service.signalClearedFor(signal)).isEqualTo(HELD_TRAIN)
	}

	@Test
	fun `a signal at STOP at install stays at STOP when the hold ends`() {
		actuator.setSignalAspect(SIGNAL, Signal.STOP, HELD_TRAIN)
		port.hold(HELD_TRAIN, HoldRelease.OnRelease)

		port.releaseHold(HELD_TRAIN)

		assertThat(signal.signal).isEqualTo(Signal.STOP)
	}

	private companion object {
		const val HELD_TRAIN = "T1"
		const val SIGNAL = "S"

		/** The speed limit of the block `S — W`, m/s: about 43 km/h. */
		const val S_TO_SWITCH_MPS = 12.0

		/** What the route-setting rule clears `S` to: the speed limit of `S — W`. */
		val ROUTE_ASPECT: Signal = forSpeed(S_TO_SWITCH_MPS)
	}
}
