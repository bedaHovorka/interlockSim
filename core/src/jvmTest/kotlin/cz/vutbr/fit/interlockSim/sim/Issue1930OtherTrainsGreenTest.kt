/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1930: a train waiting at a STOP signal must not start on a green that belongs to another train.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.runSimpleLinearTrackScenario
import cz.vutbr.fit.interlockSim.testutil.trainSpecAB
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Issue #1930: the second condition of `Train.allowingSignal`. A train that waits at a STOP signal starts only
 * when the signal allows **and** the train itself holds the route from that signal.
 *
 * Two trains queue at the entry `A` of `A — Sem — B`. The first one holds the route, but its entry signal shows
 * STOP, so its front waits for the signal. The dispatcher then takes the route back and sets it for the second
 * train, which clears the same entry signal. The first train must stay where it is. Later the route goes back to
 * the first train, and it must start: the wait was still alive, and the run went on.
 *
 * Every route change goes through the real reservation service, and no navigation answer is injected. Without
 * the condition the first train leaves its wait on the other train's green, finds no path of its own and the
 * run ends with a process failure.
 *
 * The window between the swaps stays green only because the second train starts late: it is held back behind
 * the first train until the first train's tail has vacated the entry block, and only then does the entry
 * worker grant it its first leg (`InOutWorker`). The `signalAllows = true` samples are part of the forced
 * premise: if a future change lets the second train start inside the window, its semaphore action turns the
 * entry signal to STOP about one second after its start, and the samples fail for that mechanism change, not
 * for the guarded condition.
 */
@Tag("integration-test")
@DisplayName("Issue #1930: a waiting train does not start on another train's green")
class Issue1930OtherTrainsGreenTest : KoinTestBase() {
	private companion object {
		/**
		 * Both trains are approved and the first one waits at its entry signal by this time. The fixture's
		 * default inTime (1.0) must stay below it, because the swap holds `REROUTE_TIME - time()`.
		 */
		const val REROUTE_TIME = 10.0

		/** The route goes back to the first train at this time. */
		const val RETURN_TIME = 25.0

		/**
		 * Late enough for the first train to finish its journey. The second train follows only to `Sem`: the entry
		 * worker reserves one leg, and this fixture has no dispatcher that extends the route.
		 */
		const val END_TIME = 80L

		const val SAMPLE_PERIOD = 0.5
	}

	/** What the first train did while the entry signal allowed for the second train. */
	private data class Observation(
		val signalAllows: Boolean,
		val stand: FrontStand?,
		val velocity: Double,
		val totalDistance: Double
	)

	/** Moves the entry route from the first train to the second at [REROUTE_TIME] and back at [RETURN_TIME]. */
	private class RouteSwap(
		context: DefaultSimulationContext,
		private val entry: DynamicInOut,
		private val exit: DynamicInOut,
		private val trains: List<Train>
	) : Process() {
		private val reservations = context.getRoutingServices().getPathReservationService()

		val observations = mutableListOf<Observation>()
		var standBeforeSwap: FrontStand? = null
			private set

		override suspend fun actions() {
			hold(REROUTE_TIME - time())
			val (first, second) = trains
			standBeforeSwap = first.frontStand
			moveRoute(first, second)
			while (time() < RETURN_TIME) {
				hold(SAMPLE_PERIOD)
				observations +=
					Observation(
						signalAllows = entry.inSemaphore.signal.isAllowing(),
						stand = first.frontStand,
						velocity = first.getVelocity(),
						totalDistance = first.totalDistance
					)
			}
			moveRoute(second, first)
		}

		private fun moveRoute(
			from: Train,
			to: Train
		) {
			reservations.releasePath(from.name)
			assertReservationSuccess(reservations.reservePath(to.name, entry, exit))
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("the first train stays at the signal cleared for the second, then starts on its own route")
	fun waitingTrainStartsOnlyOnItsOwnRoute() {
		val context = TestTopologies.linearPathWithSemaphoreNetwork().context.tracked()
		val entry = context.getInOuts().single { it.name == "A" }
		val exit = context.getInOuts().single { it.name == "B" }
		val trains = mutableListOf<Train>()
		val swap = RouteSwap(context, entry, exit, trains)
		val exits = mutableListOf<String>()
		context.onTrainJourneyEvent { if (it is TrainJourneyEvent.Exited) exits += it.trainId }

		val run =
			runSimpleLinearTrackScenario(
				context,
				endTime = END_TIME,
				trainSpecs = List(2) { trainSpecAB(outTime = END_TIME.toDouble()) }
			) { train ->
				trains += train
				if (trains.size == 1) {
					assertReservationSuccess(
						context.getRoutingServices().getPathReservationService().reservePath(train.name, entry, exit)
					)
					// The reservation clears the entry signal; the first train must meet it at STOP.
					entry.inSemaphore.signal = Signal.STOP
					Process.activate(swap)
				}
			}

		assertThat(swap.standBeforeSwap, name = "stand before the route moved").isEqualTo(FrontStand.SIGNAL)
		assertThat(swap.observations, name = "observations under the other train's green").isNotEmpty()
		swap.observations.forEach {
			assertThat(it, name = "first train under the other train's green")
				.isEqualTo(Observation(signalAllows = true, stand = FrontStand.SIGNAL, velocity = 0.0, totalDistance = 0.0))
		}
		// The run went on to its end, and the wait ended once the first train had its own route.
		assertThat(exits, name = "trains that left the network").containsExactly(run.trains.first().name)
	}
}
