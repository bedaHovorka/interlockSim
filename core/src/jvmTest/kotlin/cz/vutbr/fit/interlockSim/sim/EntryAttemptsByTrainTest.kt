/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.7 (Issue #1645): the entry attempts per train and the cap hits in the run record.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContextFactory
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.SimulationProcessFactory
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.sim.metrics.CapHit
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndSummary
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.testutil.runShuntingLoop
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.inject
import java.util.concurrent.TimeUnit

/**
 * Issue #1645: the run record holds the entry attempts each train used, keyed by its run-local ordinal `T<n>`, and
 * names every train that reached a count bound (`capHits`).
 *
 * On `ShuntingLoop` an entry attempt is one result of the `InOutWorker` entry reservation; a capacity refusal of
 * `ShuntingLoop.approveQueuedTrain` is not one. On `MultiTrainLoop` it is one attempt of its entry, and the
 * attempt cap shows as `MAX_ENTRY_ATTEMPTS`.
 */
class EntryAttemptsByTrainTest : KoinTestBase() {
	private val editingContextFactory: JvmEditingContextFactory by inject()

	/** Counts the entry reservations per train and refuses the first one of the second train it sees, once. */
	private class OnceRefusingService(
		private val real: PathReservationService,
		private val shared: Shared
	) : PathReservationService by real {
		override fun reservePathToAnyNextSemaphore(
			trainId: String,
			start: DynamicPathSeparator,
			next: TrackSection
		): ReservationResult {
			shared.calls[trainId] = (shared.calls[trainId] ?: 0) + 1
			if (trainId !in shared.seen) shared.seen += trainId
			if (shared.seen.size == 2 && trainId == shared.seen[1] && !shared.refused) {
				shared.refused = true
				return ReservationResult.AllPathsBlocked(attemptedPaths = 1)
			}
			return real.reservePathToAnyNextSemaphore(trainId, start, next)
		}
	}

	private class Shared {
		val calls: MutableMap<String, Int> = linkedMapOf()
		val seen: MutableList<String> = mutableListOf()
		var refused = false
	}

	private fun loadContext(shared: Shared): DefaultSimulationContext {
		val defaults = DefaultSimulationProcessFactory()
		val processFactory =
			object : SimulationProcessFactory by defaults {
				override fun createInOutWorker(
					env: SimulationEnvironment,
					inOut: DynamicInOut
				): InOutWorker =
					InOutWorker(
						env,
						inOut,
						pathReservationService = OnceRefusingService(env.getRoutingServices().getPathReservationService(), shared)
					)
			}
		return TestFixtures
			.loadShuntingSimulationContext(
				DefaultSimulationContextFactory(editingContextFactory, processFactory),
				editingContextFactory
			).tracked()
	}

	private fun summaryOf(context: DefaultSimulationContext): RunEndSummary =
		context.getMetricsServices().getMetricsCollectionService().runEndSummary()

	/** Runs `vyhybna.xml` with [TRAINS] trains; every control step also asks to admit every queued train. */
	private fun runShunting(): Pair<RunEndSummary, Shared> {
		val shared = Shared()
		val context = loadContext(shared)
		runShuntingLoop(context, END_TIME, maxTrains = TRAINS, maxConcurrentTrains = 1) { loop ->
			val wired = loop.controlStepListener
			loop.controlStepListener =
				ControlStepListener {
					wired?.onControlStep()
					// Extra asks while the station is full: capacity refusals, which are not entry attempts.
					loop.getQueuedTrains().forEach { loop.approveQueuedTrain(it.trainId) }
				}
		}
		return summaryOf(context) to shared
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a ShuntingLoop run records the entry reservations per train by ordinal`() {
		val (summary, shared) = runShunting()

		assertThat(shared.refused, name = "the injected refusal happened").isEqualTo(true)
		val expected = shared.calls.values.toList()
		val attempts = summary.entryAttemptsByTrain
		assertThat(attempts.keys.toList(), name = "keys").isEqualTo((1..attempts.size).map { "T$it" })
		assertThat(attempts.size, name = "every generated train").isEqualTo(TRAINS)
		assertThat(attempts.values.filter { it > 0 }, name = "the reservations each train made").isEqualTo(expected)
		assertThat(attempts.values.count { it == 2 }, name = "the train refused once").isEqualTo(1)
		assertThat(summary.capHits, name = "cap hits").isEmpty()
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the keys do not follow the process-wide train names`() {
		val first =
			runShunting()
				.first.entryAttemptsByTrain.keys
				.toList()
		val second =
			runShunting()
				.first.entryAttemptsByTrain.keys
				.toList()

		assertThat(second, name = "keys of the second run in this JVM").isEqualTo(first)
		assertThat(first.first()).isEqualTo("T1")
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `a MultiTrainLoop train that uses up its attempts is named with the cap`() {
		val ctx = TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = true).tracked()
		ctx.getInOuts()
		val real = ctx.getRoutingServices().getPathReservationService()
		val blocking =
			object : PathReservationService by real {
				override fun reservePath(
					trainId: String,
					start: DynamicPathSeparator,
					target: DynamicPathSeparator,
					maxDepth: Int
				): ReservationResult = ReservationResult.AllPathsBlocked(attemptedPaths = 1)
			}
		val loop =
			ReleasingMultiTrainLoop(
				ctx,
				endTime = 60L,
				trainSpecs = listOf(MultiTrainLoop.TrainSpec(inName = "A", outName = "B", inTime = 0.0, length = 20.0)),
				pathReservationService = blocking,
				maxEntryAttempts = 2,
				releaseTimes = ReleasingMultiTrainLoop.every(5.0, 60L)
			)
		ctx.setMainProcess(loop)
		ctx.run()

		val summary = ctx.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.entryAttemptsByTrain, name = "attempts").isEqualTo(mapOf("T1" to 2))
		assertThat(summary.capHits).containsExactly(CapHit("T1", RetryCap.MAX_ENTRY_ATTEMPTS))
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `a clean MultiTrainLoop run records one attempt per train and no cap hit`() {
		val ctx = TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = true).tracked()
		ctx.getInOuts()
		val loop =
			MultiTrainLoop(
				ctx,
				endTime = 60L,
				trainSpecs = listOf(MultiTrainLoop.TrainSpec(inName = "A", outName = "B", inTime = 0.0, length = 20.0))
			)
		ctx.setMainProcess(loop)
		ctx.run()

		val record = ctx.getMetricsServices().getRunRecordSource().runRecord()
		assertThat(record).isNotNull()
		assertThat(record!!.entryAttemptsByTrain).isEqualTo(mapOf("T1" to 1))
		assertThat(record.capHits).isEmpty()
		assertThat(loop.getTrainsExited(), name = "the train ran").isGreaterThan(0)
	}

	private companion object {
		const val END_TIME = 600L
		const val TRAINS = 3
	}
}
