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
import assertk.assertions.isNotEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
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
	}

	/** One entered train as the loop recorded it, without the run-local train name. */
	private data class Entry(
		val number: Int,
		val entry: String,
		val exit: String,
		val second: Double
	)

	private fun run(disturbance: ArrivalDisturbance): List<Entry> =
		entriesOf { PlannedEntries.of(PrahaPeakTimetable.trains, disturbance) }

	private fun entriesOf(draw: () -> List<PlannedEntry>): List<Entry> {
		val ctx =
			CommonTestFixtures
				.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get())
				.tracked()
		ctx.getInOuts()
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				plannedArrivals = PlannedArrivals(draw)
			)
		ctx.setMainProcess(loop)
		ctx.run()
		return loop.getPlannedEntryLog().map { Entry(it.number, it.origin, it.destination, it.second) }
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

	/** Issue #1643: two runs of one seed of the 16-train level give equal entry lists. */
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

	@Test
	fun aLoopWithoutPlannedArrivalsKeepsTheRandomGenerator() {
		val ctx =
			CommonTestFixtures
				.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get())
				.tracked()
		ctx.getInOuts()

		assertThat(ShuntingLoop(ctx, END_TIME).usesPlannedArrivals, name = "default loop").isFalse()
		assertThat(
			ShuntingLoop(ctx, END_TIME, plannedArrivals = PlannedArrivals { emptyList() }).usesPlannedArrivals,
			name = "loop with planned arrivals"
		).isTrue()
	}

	@Test
	fun plannedArrivalsRejectTheSettingsOfTheRandomGenerator() {
		val ctx =
			CommonTestFixtures
				.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get())
				.tracked()
		ctx.getInOuts()
		val plan = PlannedArrivals { emptyList() }

		assertFailsWith<IllegalArgumentException> { ShuntingLoop(ctx, END_TIME, maxTrains = 8, plannedArrivals = plan) }
		assertFailsWith<IllegalArgumentException> { ShuntingLoop(ctx, END_TIME, seed = 1L, plannedArrivals = plan) }
		assertFailsWith<IllegalArgumentException> {
			ShuntingLoop(ctx, END_TIME, switchLegalPairsOnly = true, plannedArrivals = plan)
		}
	}
}
