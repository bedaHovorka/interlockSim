/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issue #1976: which trains back a wait.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathResult
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetDiscovery
import cz.vutbr.fit.interlockSim.context.navigation.TrainNavigationService
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * Which trains back a wait in [LoopStallDeferral] (Issue #1976), on `vyhybna.xml`:
 *
 * ```
 *                doA1 ----k1---- doB1
 *   A ---- zA -- vA                vB -- zB ---- B
 *                doA2 ----k2---- doB2
 * ```
 *
 * The waiter stands at `doB1` on `k1` and needs the block `zB`-`B`, its only route. A second waiter stands at `zB` and
 * needs `k1` or `k2`.
 */
@DisplayName("Stall deferral: which trains back a wait (Issue #1976)")
class LoopStallDeferralStanceTest : KoinTestBase() {
	private lateinit var context: DefaultSimulationContext
	private lateinit var registry: PathReservationRegistry
	private val navigation = mockk<TrainNavigationService>()
	private val trains = mutableListOf<Train>()
	private val releases = mutableMapOf<String, HoldRelease?>()

	@BeforeEach
	fun load() {
		context = CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		registry = context.scope.get()
		// The waiter on k1, in front of the block that the train under test holds.
		waiterAt("doB1", WAITER)
		own(WAITER, block("doA1", "doB1"))
		own(AHEAD, block("zB", "B"))
	}

	@Test
	fun `a moving train backs a wait, a creeping one does not`() {
		ahead(velocity = 8.0)
		assertThat(backerOf(WAITER), name = "moving").isEqualTo(AHEAD)

		ahead(velocity = 0.005)
		assertThat(backerOf(WAITER), name = "creeping").isNull()
	}

	@Test
	fun `a train in a station stop backs a wait`() {
		ahead(dwelling = true)

		assertThat(backerOf(WAITER)).isEqualTo(AHEAD)
	}

	@Test
	fun `a train that has not entered yet backs nothing`() {
		ahead(velocity = 0.0)

		assertThat(backerOf(WAITER)).isNull()
	}

	@Test
	fun `a chain is backed when its head moves and not when its head cannot leave`() {
		waiterAt("zB", AHEAD)
		own(THIRD, block("doA2", "doB2"))
		train(THIRD, velocity = 8.0)
		assertThat(backerOf(WAITER), name = "the head moves").isEqualTo(THIRD)

		train(THIRD, velocity = 0.0, stand = FrontStand.NO_PATH_RETRY)
		assertThat(backerOf(WAITER), name = "the head cannot leave").isNull()
	}

	@Test
	fun `two trains that wait for each other are a cycle, also while a third train moves elsewhere`() {
		waiterAt("zB", AHEAD)
		waiterAt("doB2", THIRD)
		own(THIRD, block("doA2", "doB2"))
		own(FOURTH, block("A", "zA"))
		train(FOURTH, velocity = 8.0)

		val verdict = picture().verdictOf(WAITER)

		assertThat(verdict.backedBy, name = "backer").isNull()
		assertThat(verdict.cycle, name = "cycle").isEqualTo(listOf(WAITER, AHEAD))
		assertThat(verdict.routeFree, name = "a route is free").isFalse()
		assertThat(verdict.causeAhead(), name = "cause in the log")
			.isEqualTo("These trains wait for each other: $WAITER, $AHEAD.")
	}

	@Test
	fun `a cycle elsewhere in the station is not the cause of a wait`() {
		// The train ahead stands for a reason of its own; two other trains wait for each other at the west end.
		ahead(velocity = 0.0)
		waiterAt("zA", THIRD)
		own(THIRD, block("A", "zA"))
		waiterAt("doA2", FOURTH)
		own(FOURTH, block("doA2", "doB2"))

		assertThat(picture().verdictOf(WAITER).cycle, name = "cycle for the waiter").isNull()
		assertThat(picture().verdictOf(FOURTH).cycle, name = "cycle for a train in it").isEqualTo(listOf(FOURTH, THIRD))
	}

	@Test
	fun `a free route that nobody sets backs nothing, and the picture says so`() {
		waiterAt("zB", AHEAD)

		assertThat(backerOf(WAITER), name = "the train behind").isNull()
		assertThat(picture().verdictOf(AHEAD).routeFree, name = "k2 is free for the train ahead").isTrue()
		// Each train blocks a route of the other, but k2 resolves it: the cause is the unset route, not a cycle.
		val verdict = picture().verdictOf(WAITER)
		assertThat(verdict.cycle, name = "cycle").isNull()
		assertThat(verdict.routeFree, name = "the train behind has a free route").isFalse()
		assertThat(verdict.freeRouteTrain, name = "the train ahead with the free route").isEqualTo(AHEAD)
		assertThat(verdict.causeAhead(), name = "cause in the log")
			.isEqualTo("$AHEAD ahead has a free route, but it is not set.")
		assertThat(picture().waitsNormally(AHEAD), name = "normal wait").isFalse()
	}

	@Test
	fun `a free route is missing work also when the other route is about to clear`() {
		train(WAITER, velocity = 8.0)
		waiterAt("zB", AHEAD)

		assertThat(backerOf(AHEAD), name = "backed over k1").isEqualTo(WAITER)
		assertThat(picture().waitsNormally(AHEAD), name = "normal wait, with k2 free").isFalse()
	}

	@Test
	fun `a train at STOP with its route set backs nothing and is named`() {
		atSignal("zB", Signal.STOP, routeSet = true)

		val verdict = picture().verdictOf(WAITER)

		assertThat(verdict.backedBy, name = "backer").isNull()
		assertThat(verdict.signalTrain, name = "the train at the signal").isEqualTo(AHEAD)
	}

	@Test
	fun `a train at a signal that allows its set route starts now and backs the wait`() {
		atSignal("zB", Signal.FREE, routeSet = true)

		assertThat(backerOf(WAITER)).isEqualTo(AHEAD)
	}

	@Test
	fun `a train at a signal whose route was taken away waits like any other`() {
		atSignal("zB", Signal.STOP, routeSet = false)
		own(THIRD, block("doA2", "doB2"))
		train(THIRD, velocity = 8.0)

		assertThat(backerOf(WAITER)).isEqualTo(THIRD)
	}

	@Test
	fun `a hold until a known time backs a wait, also at STOP with the route set`() {
		atSignal("zB", Signal.STOP, routeSet = true)
		releases[AHEAD] = HoldRelease.AtSimTime(500.0)

		assertThat(backerOf(WAITER)).isEqualTo(AHEAD)
	}

	@Test
	fun `a held train that still moves backs a wait, whatever its hold`() {
		ahead(velocity = 8.0)
		val holds =
			listOf(HoldRelease.OnRelease, null, HoldRelease.AtSimTime(500.0), HoldRelease.AfterTrainClears(THIRD, "vB"))
		for (release in holds) {
			releases[AHEAD] = release
			assertThat(backerOf(WAITER), name = "moves under $release").isEqualTo(AHEAD)
		}
	}

	@Test
	fun `a hold without a known end backs nothing once the train stands or creeps, also in a station stop`() {
		for (release in listOf(HoldRelease.OnRelease, null)) {
			releases[AHEAD] = release
			ahead(velocity = 0.0)
			assertThat(backerOf(WAITER), name = "stands under $release").isNull()
			ahead(velocity = 0.005)
			assertThat(backerOf(WAITER), name = "creeps under $release").isNull()
			ahead(velocity = 0.0, dwelling = true)
			assertThat(backerOf(WAITER), name = "station stop under $release").isNull()
		}
	}

	@Test
	fun `a meet of two give-way holds is backed while one train moves and a cycle once it stands`() {
		// The train ahead stands and gives way to the third train, which has a hold for the train ahead.
		ahead(velocity = 0.0)
		releases[AHEAD] = HoldRelease.AfterTrainClears(THIRD, "vB")
		releases[THIRD] = HoldRelease.AfterTrainClears(AHEAD, "vB")
		train(THIRD, velocity = 8.0)
		assertThat(backerOf(WAITER), name = "the third train moves").isEqualTo(THIRD)

		train(THIRD, velocity = 0.0)
		val verdict = picture().verdictOf(WAITER)
		assertThat(verdict.backedBy, name = "the third train stands").isNull()
		assertThat(verdict.cycle, name = "cycle").isEqualTo(listOf(AHEAD, THIRD))
	}

	@Test
	fun `a give-way hold backs a wait only while its other train moves or is backed`() {
		atSignal("zB", Signal.STOP, routeSet = true)
		releases[AHEAD] = HoldRelease.AfterTrainClears(THIRD, "vB")
		train(THIRD, velocity = 8.0)
		assertThat(backerOf(WAITER), name = "the other train moves").isEqualTo(THIRD)

		train(THIRD, velocity = 0.0)
		assertThat(backerOf(WAITER), name = "the other train stands").isNull()

		trains.removeAll { it.name == THIRD }
		assertThat(backerOf(WAITER), name = "the other train was never admitted").isNull()
	}

	@Test
	fun `a train that waits at its entry is backed by the train on its entry block`() {
		waiterAt("B", FOURTH)
		ahead(velocity = 8.0)

		assertThat(backerOf(FOURTH)).isEqualTo(AHEAD)
	}

	@Test
	fun `the warning about a long wait is claimed once`() {
		val deferral = deferral()

		assertThat(List(3) { deferral.claimLongWaitWarning() }, name = "claims").isEqualTo(listOf(true, false, false))
	}

	private fun backerOf(trainName: String): String? = picture().verdictOf(trainName).backedBy

	private fun picture(): WaitPicture = deferral().picture()

	private fun deferral(): LoopStallDeferral {
		val routing = context.getRoutingServices()
		return LoopStallDeferral(
			trains = { trains },
			holds = { HoldsOf(releases) },
			inputs = { emptyList() },
			targetQuery = routing.getReservationTargetQuery(),
			discovery = ReservationTargetDiscovery(routing.getTopologyNavigator(), context),
			navigation = navigation,
			registry = registry
		)
	}

	private class HoldsOf(
		private val releases: Map<String, HoldRelease?>
	) : TrainHoldEvaluator {
		override fun evaluateHolds() = Unit

		override fun heldTrainsWithoutRoute(): List<String> = emptyList()

		override fun isHeld(trainId: String): Boolean = trainId in releases

		override fun holdReleaseOf(trainId: String): HoldRelease? = releases[trainId]

		override fun holdEndedAt(trainId: String): Double? = null
	}

	private fun ahead(
		velocity: Double = 0.0,
		dwelling: Boolean = false
	) = train(AHEAD, velocity = velocity, dwelling = dwelling)

	private fun waiterAt(
		place: String,
		trainName: String
	) = train(trainName, stand = FrontStand.PATH_WAIT, at = separator(place))

	private fun atSignal(
		place: String,
		aspect: Signal,
		routeSet: Boolean
	) {
		val semaphore = separator(place) as DynamicRailSemaphore
		semaphore.signal = aspect
		every { navigation.findReservedPathForTrain(AHEAD, semaphore) } returns
			if (routeSet) mockk<PathResult.Available>() else mockk<PathResult.OwnershipConflict>()
		train(AHEAD, stand = FrontStand.SIGNAL, at = semaphore)
	}

	/** Puts a train into the loop, in place of an earlier one of the same name. */
	private fun train(
		trainName: String,
		velocity: Double = 0.0,
		dwelling: Boolean = false,
		stand: FrontStand? = null,
		at: DynamicPathSeparator? = null
	) {
		val train =
			mockk<Train> {
				every { name } returns trainName
				every { terminated() } returns false
				every { frontStand } returns stand
				every { standsAt } returns at
				every { getVelocity() } returns velocity
				every { isStationDwelling } returns dwelling
				every { plannedReadySecond } returns null
			}
		val index = trains.indexOfFirst { it.name == trainName }
		if (index >= 0) trains[index] = train else trains += train
	}

	private fun own(
		trainName: String,
		block: DynamicTrackBlock
	) {
		registry.registerAtomic(trainName, listOf(block))
	}

	private fun separator(name: String): DynamicPathSeparator =
		context.getInOuts().firstOrNull { it.name == name }
			?: context.cellsOfType<DynamicRailSemaphore>().single { it.name == name }

	private fun block(
		first: String,
		second: String
	): DynamicTrackBlock =
		context
			.getGraph()
			.values()
			.filterIsInstance<DynamicTrackBlock>()
			.distinct()
			.single { block -> block.ends().map { separatorName(it) }.toSet() == setOf(first, second) }

	private companion object {
		const val WAITER = "Train #1"
		const val AHEAD = "Train #2"
		const val THIRD = "Train #3"
		const val FOURTH = "Train #4"
	}
}
