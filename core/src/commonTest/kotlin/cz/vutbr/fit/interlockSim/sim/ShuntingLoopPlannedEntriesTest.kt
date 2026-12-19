/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.2 (Issue #1590): the planned entries of the Praha peak timetable on ShuntingLoop.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.prepareShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.runShuntingLoop
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.koin.core.component.get
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The arrival seam of Issue #1590: a [ShuntingLoop] given [PlannedArrivals] queues each planned train
 * at its entry InOut at its entry second, bound for its planned exit, instead of running the random
 * [Generator]. No dispatcher is wired, so every train stays queued at its entry; the entry record is
 * all this test reads. Runs on every KMP target.
 */
class ShuntingLoopPlannedEntriesTest : CommonKoinTestBase() {
	private companion object {
		/** Past the latest possible entry: second 3300 + 600 s late + the spacing of the entry line. */
		const val END_TIME: Long = 4500L

		/** Long enough for the first planned train to enter, stand its dwell and leave. */
		const val PENDING_END_TIME: Long = 1800L
	}

	/** One entered train as the loop recorded it, without the run-local train name. */
	private data class Entry(
		val number: Int,
		val entry: String,
		val exit: String,
		val second: Double
	)

	private fun newContext(): DefaultSimulationContext =
		CommonTestFixtures
			.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get())
			.tracked()

	private fun run(disturbance: ArrivalDisturbance): List<Entry> =
		run(PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains, disturbance) })

	private fun entriesOf(draw: () -> List<PlannedEntry>): List<Entry> = run(PlannedArrivals(draw))

	/** Runs a planned loop without a dispatcher and returns the entry record it logged. */
	private fun run(plannedArrivals: PlannedArrivals): List<Entry> {
		val loop = runShuntingLoop(newContext(), END_TIME, plannedArrivals = plannedArrivals, wireDispatcher = { _, _ -> })
		return loop.getPlannedEntryLog().map { Entry(it.number, it.origin, it.destination, it.second) }
	}

	/** Runs a planned loop whose generator fails at t=0, and returns the failure the context threw. */
	private fun runFailure(plan: List<PlannedEntry>): ProcessFailedException {
		val context = newContext()
		prepareShuntingLoop(context, END_TIME, plannedArrivals = PlannedArrivals { plan }, wireDispatcher = { _, _ -> })
		// The planned generator (not the main process) dies, so the context throws a
		// ProcessFailedException from run() after it has stopped the kernel in the failing turn (Issue #1112).
		return assertFailsWith<ProcessFailedException> { context.run() }
	}

	@Test
	fun withNoDisturbanceTheEntriesEqualTheTimetableTrainByTrain() {
		val entries = run(ArrivalDisturbance.None).sortedBy { it.number }

		assertThat(entries, name = "entries of the no-disturbance run").isEqualTo(
			PrahaPeakTimetable.trains.map { Entry(it.number, it.entry, it.exit, it.arrivalSecond) }
		)
	}

	/** Issue #1643: the no-disturbance run of the 16-train level enters its 16 rows, train by train. */
	@Test
	fun withNoDisturbanceTheLevel16EntriesEqualItsRowsTrainByTrain() {
		val level = PrahaPeakTimetable.Level.LEVEL_16
		val entries = entriesOf { PlannedEntries.ofLevel(level, ArrivalDisturbance.None) }.sortedBy { it.number }

		assertThat(entries, name = "entries of the no-disturbance level-16 run").isEqualTo(
			level.trains.map { Entry(it.number, it.entry, it.exit, it.arrivalSecond) }
		)
	}

	/**
	 * Issue #1643: two runs of one seed of the 16-train level give equal entry lists. The entry list is the one seeded
	 * input of a run (one `Random` draws it before the first train enters); everything after it is the deterministic
	 * kernel, so equal entry lists give equal event lists. The per-seed outcome of whole control runs, the event list's
	 * observable result, is pinned by `PrahaLevel16ControlArmGoldenTest`.
	 */
	@Test
	fun oneSeedOfTheLevel16GivesOneEntryList() {
		val level = PrahaPeakTimetable.Level.LEVEL_16
		val first = entriesOf { PlannedEntries.ofLevel(level, ArrivalDisturbance.Normal(3L)) }
		val again = entriesOf { PlannedEntries.ofLevel(level, ArrivalDisturbance.Normal(3L)) }

		assertThat(again, name = "second run of seed 3").isEqualTo(first)
		assertThat(first.size, name = "entries of seed 3").isEqualTo(level.trains.size)
	}

	@Test
	fun oneSeedGivesOneEntryListAndTwoSeedsDifferOnlyInTheEntryTime() {
		val first = run(ArrivalDisturbance.Normal(3L))
		val again = run(ArrivalDisturbance.Normal(3L))
		val other = run(ArrivalDisturbance.Normal(4L))

		assertThat(again, name = "second run of seed 3").isEqualTo(first)
		assertThat(other.map { it.copy(second = 0.0) }.sortedBy { it.number }, name = "seed 4 without the entry time")
			.isEqualTo(first.map { it.copy(second = 0.0) }.sortedBy { it.number })
		assertThat(other.map { it.second }, name = "entry times of seed 4").isNotEqualTo(first.map { it.second })
	}

	/**
	 * Issue #1644: the run-local name of each planned train finds its timetable number through the loop, for two seeds;
	 * a name the loop never queued, and every name of a loop without a plan, finds none.
	 */
	@Test
	fun eachQueuedPlannedTrainNameFindsItsTrainNumber() {
		listOf(3L, 4L).forEach { seed ->
			val loop =
				runShuntingLoop(
					newContext(),
					END_TIME,
					plannedArrivals =
						PlannedArrivals {
							PlannedEntries.of(
								PrahaPeakTimetable.trains,
								ArrivalDisturbance.Normal(seed)
							)
						},
					wireDispatcher = { _, _ -> }
				)
			val log = loop.getPlannedEntryLog()

			assertThat(log.size, name = "entered trains of seed $seed").isEqualTo(PrahaPeakTimetable.trains.size)
			log.forEach { entered ->
				assertThat(loop.plannedTrainNumberOf(entered.trainName), name = "number of ${entered.trainName}, seed $seed")
					.isEqualTo(entered.number)
			}
			assertThat(loop.plannedTrainNumberOf("Train #0"), name = "a name never queued").isNull()
		}
	}

	/** One control-step reading of the first planned train: when, whether listed as stop-pending, its ready second. */
	private data class PendingSample(
		val second: Double,
		val pending: Boolean,
		val readySecond: Double?
	)

	/**
	 * The planned-stop fact of the planning snapshot (#1678 chain ruling, 2026-12-15): a planned train is listed in
	 * `plannedStopPendingTrains` from its queueing until its ready second, and then not. The synchronous rule
	 * dispatcher moves the train; a sampler reads the published snapshot at every control step before it acts.
	 */
	@Test
	fun aPlannedTrainIsListedAsStopPendingFromQueueingUntilItsReadySecondAndThenNot() {
		val samples = mutableListOf<PendingSample>()
		val plan = PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains.take(1), ArrivalDisturbance.None) }
		runShuntingLoop(newContext(), PENDING_END_TIME, plannedArrivals = plan, beforeRun = { loop ->
			val dispatcherStep = checkNotNull(loop.controlStepListener)
			loop.controlStepListener =
				ControlStepListener {
					val snapshot = loop.latestDispatchLoopSnapshot()
					val train =
						snapshot.queuedTrains.firstOrNull()?.trainId
							?: snapshot.snapshot.trainPerceptions
								.firstOrNull()
								?.trainId
					if (train != null) {
						val ready = loop.getApprovedTrains().firstOrNull { it.name == train }?.plannedReadySecond
						val pending = train in snapshot.plannedStopPendingTrains
						samples += PendingSample(snapshot.snapshot.simTime, pending, ready)
					}
					dispatcherStep.onControlStep()
				}
		})

		val readySecond = checkNotNull(samples.lastOrNull { it.readySecond != null }?.readySecond) { "never stood" }
		assertThat(samples.first().pending, name = "pending at queueing").isTrue()
		assertThat(samples.filter { it.second < readySecond }.all { it.pending }, name = "pending before $readySecond")
			.isTrue()
		val after = samples.filter { it.second >= readySecond }
		assertThat(after.isNotEmpty(), name = "a sample at or after the ready second").isTrue()
		assertThat(after.none { it.pending }, name = "pending at or after $readySecond").isTrue()
	}

	@Test
	fun aLoopWithoutPlannedArrivalsKeepsTheRandomGenerator() {
		val ctx = newContext()

		assertThat(ShuntingLoop(ctx, END_TIME).usesPlannedArrivals, name = "default loop").isFalse()
		assertThat(
			ShuntingLoop(ctx, END_TIME, plannedArrivals = PlannedArrivals { emptyList() }).usesPlannedArrivals,
			name = "loop with planned arrivals"
		).isTrue()
	}

	/**
	 * Issue #1644: on a real generator run the loop queues its trains through the generator, so every train name the
	 * loop actually moved looks up nothing in the plan map (`TrainPlanHolder.rowOf` finds no row for any of them,
	 * either — the holder reads the same map through the loop).
	 */
	@Test
	fun aGeneratorRunMovesTrainsThePlanLookupNeverFinds() {
		val loop = runShuntingLoop(newContext(), END_TIME, wireDispatcher = { _, _ -> })
		val names = loop.getAllBlockTransitions().keys.toList()

		assertThat(names, name = "trains the generator moved").isNotEmpty()
		names.forEach { name ->
			assertThat(loop.plannedTrainNumberOf(name), name = "plan row of $name").isNull()
		}
	}

	@Test
	fun plannedArrivalsRejectTheSettingsOfTheRandomGenerator() {
		val ctx = newContext()
		val plan = PlannedArrivals { emptyList() }

		assertFailsWith<IllegalArgumentException> { ShuntingLoop(ctx, END_TIME, maxTrains = 8, plannedArrivals = plan) }
		assertFailsWith<IllegalArgumentException> { ShuntingLoop(ctx, END_TIME, seed = 1L, plannedArrivals = plan) }
		assertFailsWith<IllegalArgumentException> {
			ShuntingLoop(ctx, END_TIME, switchLegalPairsOnly = true, plannedArrivals = plan)
		}
	}

	@Test
	fun aPlanWithNoEntriesQueuesNothingAndEndsTheRun() {
		val entries = run(PlannedArrivals { emptyList() })

		assertThat(entries, name = "entry log of the empty plan").isEqualTo(emptyList())
	}

	/**
	 * A [PlannedEntry] whose seconds the loop cannot run is unrepresentable (Issue #1590): a
	 * non-finite or negative entry second would wedge the generator's hold-until-entry loop into a
	 * spin with no suspension point, and a non-finite departure second would flow into the train's
	 * timetable. The type rejects both in its [PlannedEntry.init], as `HoldRelease.AtSimTime` does.
	 */
	private fun assertUnrepresentable(
		expectedMessage: String,
		entry: () -> PlannedEntry
	) {
		val failure = assertFailsWith<IllegalArgumentException> { entry() }

		assertThat(failure.message, name = "message").isEqualTo(expectedMessage)
	}

	@Test
	fun anEntryWithNaNEntrySecondIsUnrepresentable() =
		assertUnrepresentable("Planned train 1: entrySecond must be a finite, non-negative second, was NaN") {
			PlannedEntry(1, "A", "B", Double.NaN, 0.0, 100.0)
		}

	@Test
	fun anEntryWithInfiniteEntrySecondIsUnrepresentable() =
		assertUnrepresentable("Planned train 1: entrySecond must be a finite, non-negative second, was Infinity") {
			PlannedEntry(1, "A", "B", Double.POSITIVE_INFINITY, 0.0, 100.0)
		}

	@Test
	fun anEntryWithNegativeEntrySecondIsUnrepresentable() =
		assertUnrepresentable("Planned train 1: entrySecond must be a finite, non-negative second, was -30.0") {
			PlannedEntry(1, "A", "B", -30.0, 0.0, 100.0)
		}

	@Test
	fun anEntryWithNaNPlannedDepartureSecondIsUnrepresentable() =
		assertUnrepresentable("Planned train 1: plannedDepartureSecond must be finite, was NaN") {
			PlannedEntry(1, "A", "B", 42.0, Double.NaN, 100.0)
		}

	/**
	 * The list-level rules the type cannot see (Issue #1590): a completed plan fails the run at t=0
	 * when its train numbers repeat or its InOut names do not resolve, not at the train's entry
	 * second, mid-run.
	 */
	@Test
	fun aPlanWithDuplicateTrainNumbersIsRejectedAtTheStart() {
		val failure =
			runFailure(
				listOf(
					PlannedEntry(7, "A", "B", 0.0, 0.0, 100.0),
					PlannedEntry(7, "C", "B", 60.0, 0.0, 100.0)
				)
			)

		assertThat(failure.processFailure.exceptionType, name = "exception type")
			.isEqualTo("IllegalArgumentException")
		assertThat(failure.processFailure.message, name = "message")
			.isEqualTo("Planned train numbers must be unique, found these more than once: 7")
	}

	@Test
	fun aPlanWithUnknownInOutNamesIsRejectedAtTheStart() {
		val failure =
			runFailure(listOf(PlannedEntry(1, "Nowhere", "Also Nowhere", 42.0, 42.0, 100.0)))

		assertThat(failure.processFailure.exceptionType, name = "exception type")
			.isEqualTo("IllegalArgumentException")
		assertThat(failure.processFailure.message, name = "message")
			.isEqualTo("Planned train 1: no InOut named Nowhere")
	}
}
