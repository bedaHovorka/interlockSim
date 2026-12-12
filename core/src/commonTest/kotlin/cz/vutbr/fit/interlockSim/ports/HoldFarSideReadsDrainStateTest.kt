/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Issue #1581: the far-side check of [DefaultTrainLifecyclePort.hold] reads the drain state (the state after the
 * earlier commands of the drain), and reads it only for a give-way hold that passed the earlier checks, so a hold
 * of another kind, or one refused before the check, costs no capture. [drainStateOf] builds that state from the
 * published snapshot and a live capture.
 */
class HoldFarSideReadsDrainStateTest {
	private lateinit var world: FakeHoldWorld
	private var reads = 0

	@BeforeTest
	fun setUp() {
		world = FakeHoldWorld(time = 100.0)
		world.active += setOf("T1", "T3")
		world.signalAhead["T1"] = "S1"
		world.aspects["S1"] = Signal.FREE
		reads = 0
	}

	private fun portReading(state: DispatchLoopSnapshot): DefaultTrainLifecyclePort =
		DefaultTrainLifecyclePort(world, {
			reads++
			state
		}, { TranslatorFixtures.routeTable })

	@Test
	fun `a time hold and an open hold read no drain state`() {
		val port = portReading(TranslatorFixtures.snapshot())

		port.hold("T1", HoldRelease.AtSimTime(200.0))
		port.releaseHold("T1")
		port.hold("T1", HoldRelease.OnRelease)

		assertThat(reads).isEqualTo(0)
	}

	@Test
	fun `a give-way hold refused before the far-side check reads no drain state`() {
		val port = portReading(TranslatorFixtures.snapshot())

		port.hold("T2", HoldRelease.AfterTrainClears("T3", "B"))
		port.hold("T1", HoldRelease.AfterTrainClears("T1", "B"))
		port.hold("T1", HoldRelease.OnRelease)
		port.hold("T1", HoldRelease.AfterTrainClears("T3", "B"))

		assertThat(reads, name = "inactive train, self, already held").isEqualTo(0)
	}

	@Test
	fun `a give-way hold reads the drain state once and is judged on it`() {
		// X = T3 runs on R3 (S3 -> B): B is ahead of it in this state; in a state without R3 it is not.
		val accepted = portReading(TranslatorFixtures.snapshot(routes = listOf(TranslatorFixtures.r3)))
		assertThat(accepted.hold("T1", HoldRelease.AfterTrainClears("T3", "B"))).isEqualTo(HoldOutcome.Accepted)
		assertThat(reads).isEqualTo(1)

		setUp()
		val refused = portReading(TranslatorFixtures.snapshot(routes = emptyList()))
		assertThat(refused.hold("T1", HoldRelease.AfterTrainClears("T3", "B")))
			.isInstanceOf(HoldOutcome.Refused::class)
		assertThat(reads).isEqualTo(1)
	}

	@Test
	fun `the drain state takes the live railway and the published tick`() {
		val published = TranslatorFixtures.snapshot(tick = 7L)
		val live = TranslatorFixtures.snapshot(tick = 99L, routes = emptyList()).snapshot

		val state = drainStateOf(published, live)

		assertThat(state.snapshot).isSameInstanceAs(live)
		assertThat(state.tick).isEqualTo(7L)
		assertThat(state.queuedTrains).isEqualTo(published.queuedTrains)
	}

	@Test
	fun `a train admitted earlier in the drain is active in the drain state and no longer queued`() {
		val published =
			TranslatorFixtures.snapshot().copy(
				queuedTrains =
					listOf(
						QueuedTrainObservation("T4", destinationInOutName = "B", entryInOutName = "A"),
						QueuedTrainObservation("T5", destinationInOutName = "A", entryInOutName = "B")
					)
			)
		val live =
			TranslatorFixtures
				.snapshot(
					perceptions = listOf(TranslatorFixtures.perception("T1", "S1"), TranslatorFixtures.perception("T4", "A"))
				).snapshot

		val state = drainStateOf(published, live)

		assertThat(state.queuedTrains.map { it.trainId }).containsExactly("T5")
		assertThat(state.snapshot.trainPerception("T4")?.trainId).isEqualTo("T4")
	}
}
