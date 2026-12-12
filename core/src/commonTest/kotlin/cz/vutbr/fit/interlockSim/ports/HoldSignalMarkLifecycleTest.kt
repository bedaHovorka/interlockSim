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
import assertk.assertions.containsOnly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The held-signal mark and the expiry clocks over the life of a hold of [DefaultTrainLifecyclePort] (Issue #1484
 * row (a), rulings H1, H3, C1): the hold signal is marked and the train's clocks frozen at install; at the end the
 * mark goes first, on every branch (release, exit, a signal that is no longer the hold signal, the run end), the
 * clocks thaw, and the signal is cleared again only by the route rule when it showed a proceed aspect at install or
 * when route setting withheld a clearing from it during the hold.
 *
 * T1 stands at S1 with its route set ([FakeHoldWorld.withRouteAhead]).
 */
class HoldSignalMarkLifecycleTest {
	private lateinit var world: FakeHoldWorld
	private lateinit var port: DefaultTrainLifecyclePort

	@BeforeTest
	fun setUp() {
		world = FakeHoldWorld(time = 100.0)
		world.active += setOf("T1", "T3")
		world.signalAhead["T1"] = "S1"
		world.aspects["S1"] = Signal.FREE
		world.withRouteAhead += "T1"
		port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
	}

	@Test
	fun `a hold marks its signal and freezes the train's clocks`() {
		port.hold("T1", HoldRelease.OnRelease)

		assertThat(world.held).containsOnly("S1")
		assertThat(world.frozen).containsOnly("T1")
	}

	@Test
	fun `a refused hold marks nothing and freezes nothing`() {
		world.signalAhead.remove("T1")

		port.hold("T1", HoldRelease.OnRelease)

		assertThat(world.held).isEmpty()
		assertThat(world.frozen).isEmpty()
	}

	@Test
	fun `a released hold unmarks its signal before it clears it again and thaws the clocks`() {
		val unmarkedAtReclear = mutableListOf<Boolean>()
		world.continuationAspects["S1"] = Signal.S40
		val recording =
			object : HoldWorld by world {
				override fun reclearForRoute(
					train: String,
					signal: String
				): Boolean {
					unmarkedAtReclear += signal !in world.held
					return world.reclearForRoute(train, signal)
				}
			}
		val recordingPort =
			DefaultTrainLifecyclePort(recording, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })
		recordingPort.hold("T1", HoldRelease.OnRelease)

		recordingPort.releaseHold("T1")

		assertThat(unmarkedAtReclear).containsExactly(true)
		assertThat(world.held).isEmpty()
		assertThat(world.frozen).isEmpty()
		assertThat(world.thawed).containsExactly("T1")
		assertThat(world.aspects["S1"]).isEqualTo(Signal.S40)
	}

	@Test
	fun `a held train that exits unmarks its signal and thaws its clocks`() {
		port.hold("T1", HoldRelease.OnRelease)

		world.active -= "T1"
		port.evaluateHolds()

		assertThat(world.held).isEmpty()
		assertThat(world.thawed).containsExactly("T1")
	}

	@Test
	fun `a hold whose signal is no longer the train's hold signal still unmarks it`() {
		port.hold("T1", HoldRelease.OnRelease)
		world.signalAhead["T1"] = "S2"

		port.releaseHold("T1")

		assertThat(world.held).isEmpty()
		assertThat(world.aspects["S1"], name = "a passed signal is left as it is").isEqualTo(Signal.STOP)
	}

	@Test
	fun `a run end unmarks every hold signal and thaws every held train`() {
		world.active += "T2"
		world.signalAhead["T2"] = "S2"
		world.aspects["S2"] = Signal.FREE
		port.hold("T1", HoldRelease.OnRelease)
		port.hold("T2", HoldRelease.AtSimTime(500.0))

		port.forgetRun()

		assertThat(world.held).isEmpty()
		assertThat(world.frozen).isEmpty()
		assertThat(world.thawed).containsExactly("T1", "T2")
	}

	@Test
	fun `a signal at STOP at install is cleared at the end when route setting was withheld from it`() {
		world.aspects["S1"] = Signal.STOP
		port.hold("T1", HoldRelease.OnRelease)
		world.suppressed += "S1"

		port.releaseHold("T1")

		assertThat(world.aspects["S1"]).isEqualTo(Signal.FREE)
	}

	@Test
	fun `a signal at STOP at install with nothing withheld stays at STOP at the end`() {
		world.aspects["S1"] = Signal.STOP
		port.hold("T1", HoldRelease.OnRelease)

		port.releaseHold("T1")

		assertThat(world.aspects["S1"]).isEqualTo(Signal.STOP)
	}

	/**
	 * F3 of the #1610 review: the mark is per signal, so two live holds on one signal would let the end of the first
	 * unmark it (and clear it again) under the second. A second hold on a signal that already carries a live hold is
	 * refused instead, so the end of the first never leaves a hold on an unmarked signal.
	 */
	@Test
	fun `a second hold on a signal that carries a live hold is refused and the first keeps its mark`() {
		world.signalAhead["T3"] = "S1"
		port.hold("T1", HoldRelease.OnRelease)

		val second = port.hold("T3", HoldRelease.OnRelease)

		assertThat(second).isInstanceOf<HoldOutcome.Refused>()
		assertThat((second as HoldOutcome.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(port.isHeld("T3"), name = "T3 is not held").isFalse()
		assertThat(world.held, name = "S1 keeps T1's mark").containsOnly("S1")
		assertThat(world.frozen, name = "T3's clocks run").containsOnly("T1")
		port.releaseHold("T1")
		assertThat(world.held, name = "the end of T1's hold leaves no live hold on S1").isEmpty()
		assertThat(port.isHeld("T3")).isFalse()
	}

	@Test
	fun `a run end clears the expiry clocks after it thaws the held trains`() {
		port.hold("T1", HoldRelease.OnRelease)

		port.forgetRun()

		assertThat(world.clocksCleared, name = "the clocks are cleared once, after the thaw").isEqualTo(1)
		assertThat(world.thawed).containsExactly("T1")
	}
}
