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
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * ADR part 2 §2.5 and its named test for #1483: when a hold of [DefaultTrainLifecyclePort] ends.
 *
 * - `AfterTrainClears`: X passing, X exiting, X never arriving; X already on a block bounded by P when the hold
 *   is installed, wholly on the approach-side block and straddling P with its tail on it (the install-time
 *   latch: the hold ends when X leaves P, not when X exits);
 * - `AtSimTime`: a hold of d = 10 s committed late (tick 50, t_D = 100 s) ends at t_D + 10 s, not at once;
 * - `OnRelease` never ends by itself; `releaseHold` ends any hold.
 *
 * The held train T1 stands at S1 with its route set; the train it gives way to is T3, whose route R3 runs to B
 * (the [TranslatorFixtures] station), so `clear_of` = B is ahead of T3.
 */
class TrainLifecyclePortHoldReleaseTest {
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

	private fun giveWay() = port.hold("T1", HoldRelease.AfterTrainClears("T3", "B"))

	private fun step(at: Double) {
		world.time = at
		port.evaluateHolds()
	}

	@Test
	fun `a hold puts the hold signal to STOP for the held train`() {
		assertThat(giveWay()).isEqualTo(HoldOutcome.Accepted)

		assertThat(world.aspectWrites).containsExactly(Triple("S1", Signal.STOP, "T1"))
		assertThat(port.isHeld("T1")).isTrue()
	}

	@Test
	fun `a give-way hold ends when X has passed P`() {
		giveWay()
		step(102.0)
		world.onto("T3", "B")
		step(104.0)
		assertThat(port.isHeld("T1"), name = "held while X is on P").isTrue()

		world.offOf("T3", "B")
		step(106.0)

		assertThat(port.isHeld("T1")).isFalse()
		assertThat(world.aspects["S1"], name = "the signal cleared again for the set route").isEqualTo(Signal.FREE)
	}

	@Test
	fun `a give-way hold ends when X exits`() {
		giveWay()
		step(102.0)

		world.active -= "T3"
		step(104.0)

		assertThat(port.isHeld("T1")).isFalse()
	}

	@Test
	fun `a give-way hold stays while X never arrives`() {
		giveWay()

		for (time in 102..400 step 2) step(time.toDouble())

		assertThat(port.isHeld("T1")).isTrue()
		assertThat(world.aspects["S1"]).isEqualTo(Signal.STOP)
	}

	@Test
	fun `X wholly on the approach-side block at install ends the hold when X leaves P`() {
		world.onto("T3", "B")
		giveWay()
		step(102.0)
		assertThat(port.isHeld("T1")).isTrue()

		world.offOf("T3", "B")
		step(104.0)

		assertThat(port.isHeld("T1"), name = "released on leaving P, before X exits").isFalse()
		assertThat(world.active).isEqualTo(setOf("T1", "T3"))
	}

	@Test
	fun `X straddling P with its tail on the approach block at install ends the hold when X leaves P`() {
		// Front beyond P on the next block (bounded by P and S9), tail still on the approach block (bounded by P).
		world.onto("T3", "B", "S9")
		giveWay()
		step(102.0)
		world.offOf("T3", "B")
		world.onto("T3", "S9")
		step(104.0)

		assertThat(port.isHeld("T1")).isFalse()
	}

	@Test
	fun `X crossing P between two control steps sets the latch from the occupancy event`() {
		giveWay()

		world.occupationEvent("T3", "B")
		step(102.0)

		assertThat(port.isHeld("T1")).isFalse()
	}

	@Test
	fun `a timed hold committed late ends at its sim time and not at once`() {
		// t_D = 100 s (tick 50, two simulated seconds per control step); d = 10 s.
		port.hold("T1", HoldRelease.AtSimTime(100.0 + 10.0))
		step(102.0)
		step(108.0)
		assertThat(port.isHeld("T1"), name = "held before t_D + d").isTrue()

		step(110.0)

		assertThat(port.isHeld("T1")).isFalse()
	}

	@Test
	fun `an OnRelease hold never ends by itself and releaseHold ends it`() {
		port.hold("T1", HoldRelease.OnRelease)
		for (time in 102..1000 step 2) step(time.toDouble())
		assertThat(port.isHeld("T1")).isTrue()

		assertThat(port.releaseHold("T1")).isEqualTo(HoldOutcome.Accepted)

		assertThat(port.isHeld("T1")).isFalse()
		assertThat(world.aspects["S1"]).isEqualTo(Signal.FREE)
	}

	@Test
	fun `releaseHold of a train that is not held is refused NO_ROUTE_HELD`() {
		val outcome = port.releaseHold("T1")

		assertThat(outcome).isInstanceOf(HoldOutcome.Refused::class)
		assertThat((outcome as HoldOutcome.Refused).denial.code).isEqualTo(DenialCode.NO_ROUTE_HELD)
	}

	@Test
	fun `the refusal of releaseHold says the train is not held and not that it has no route`() {
		val denial = (port.releaseHold("T1") as HoldOutcome.Refused).denial

		assertThat(denial.detail).isEqualTo("Train 'T1' is not held; there is no hold to release")
	}

	@Test
	fun `a low-level hold of a train until it clears a point itself is refused DROPPED_INVALID`() {
		val outcome = port.hold("T1", HoldRelease.AfterTrainClears("T1", "B"))

		assertThat((outcome as HoldOutcome.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(outcome.denial.detail).isEqualTo("Train 'T1' cannot be held until it clears 'B' itself")
		assertThat(world.aspectWrites, name = "no STOP for a refused hold").isEmpty()
		assertThat(port.isHeld("T1")).isFalse()
	}

	@Test
	fun `a released hold gives the signal the aspect of the route set now`() {
		world.continuationAspects["S1"] = Signal.S40
		port.hold("T1", HoldRelease.OnRelease)

		port.releaseHold("T1")

		assertThat(world.aspects["S1"], name = "the route's aspect, not the FREE of install").isEqualTo(Signal.S40)
	}

	@Test
	fun `a released hold does not clear the signal again when the route is gone`() {
		port.hold("T1", HoldRelease.AtSimTime(104.0))
		world.withRouteAhead -= "T1"

		step(104.0)

		assertThat(port.isHeld("T1")).isFalse()
		assertThat(world.aspects["S1"]).isEqualTo(Signal.STOP)
	}

	@Test
	fun `a train with no signal left ahead is refused DROPPED_INVALID`() {
		world.signalAhead.remove("T1")

		val outcome = port.hold("T1", HoldRelease.OnRelease)

		assertThat((outcome as HoldOutcome.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(world.aspectWrites).isEmpty()
	}

	@Test
	fun `a second hold of a held train is refused DROPPED_INVALID`() {
		port.hold("T1", HoldRelease.OnRelease)

		val outcome = port.hold("T1", HoldRelease.AtSimTime(200.0))

		assertThat((outcome as HoldOutcome.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
	}

	@Test
	fun `a run end forgets the holds and the latch subscription and leaves the signal as it is`() {
		giveWay()
		val writes = world.aspectWrites.toList()

		port.forgetRun()

		assertThat(port.isHeld("T1"), name = "held after the run end").isFalse()
		assertThat(world.watcherCount, name = "latch subscriptions after the run end").isEqualTo(0)
		assertThat(world.aspectWrites, name = "no signal write at the run end").isEqualTo(writes)
		assertThat(giveWay(), name = "the next run's hold").isEqualTo(HoldOutcome.Accepted)
		assertThat(world.watcherCount, name = "latch subscriptions in the next run").isEqualTo(1)
	}

	@Test
	fun `a held train that exits leaves the hold table`() {
		port.hold("T1", HoldRelease.OnRelease)

		world.active -= "T1"
		step(102.0)

		assertThat(port.isHeld("T1")).isFalse()
	}
}
