/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP4.5 (#1471): build time and size of the Praha route table.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import java.lang.management.ManagementFactory
import kotlin.test.Test

/**
 * The Praha hl.n. route table (Issue #1471): records the build time, the entry and section counts
 * and the simulation thread's allocated bytes for the PR (reference: 110 InOut pairs searched in
 * 121 ms, `SP4-bounded-route-search.md` (demand index)). Each round builds on a fresh context, so the navigator's
 * route cache starts cold, as it does for a consumer.
 *
 * **Tripwire, not a benchmark:** a build must stay at or below [BUILD_TRIPWIRE_MILLIS] (about 16 times
 * the 105–122 ms measured for the #1471 ruling). The counts are pinned.
 *
 * Issue #1588 (PR 1): production builds the table of the Station variant (`praha-hlavni-nadrazi-station.xml`, the
 * network of the Praha examples) through the public entry [buildRouteTable] at wiring; its counts and build time are
 * recorded and pinned the same way, beside the `:core-test` fixture's.
 */
@Tag("integration-test")
class PrahaRouteTableBuildBudgetTest : CommonKoinTestBase() {
	private companion object {
		const val BUILD_TRIPWIRE_MILLIS: Long = 2_000L
		const val ROUNDS: Int = 3
		const val NANOS_PER_MILLI: Double = 1_000_000.0

		/** Elementary pairs, entries and sections; through pairs, found pairs, entries and sections. */
		val PINNED_COUNTS = listOf(91, 132, 764, 110, 30, 216, 3_428)

		/** The same counts for the Station variant that production builds (Issue #1588). */
		val PINNED_STATION_COUNTS = listOf(81, 143, 961, 110, 30, 216, 3_212)
	}

	private fun counts(table: RouteTable): List<Int> {
		val elementary = table.routes.values.flatMap { (it as RouteLookup.Found).routes }
		val through =
			table.throughRoutes.values
				.filterIsInstance<RouteLookup.Found>()
				.flatMap { it.routes }
		return listOf(
			table.routes.size,
			elementary.size,
			elementary.sumOf { it.sectionIds.size },
			table.throughRoutes.size,
			table.throughRoutes.values.count { it is RouteLookup.Found },
			through.size,
			through.sumOf { it.sectionIds.size }
		)
	}

	@Test
	fun thePrahaRouteTableBuildsWithinTheTripwire() {
		measureRounds("Praha route table (#1471)", NetworkResources.PRAHA_HLAVNI_NADRAZI_XML, PINNED_COUNTS) {
			RouteTableBuilder.build(it)
		}
	}

	@Test
	fun theStationVariantThatProductionBuildsBuildsWithinTheTripwire() {
		measureRounds(
			"Praha Station variant route table (#1588)",
			NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML,
			PINNED_STATION_COUNTS
		) { buildRouteTable(it) }
	}

	private fun measureRounds(
		label: String,
		xml: String,
		pinned: List<Int>,
		build: (DefaultSimulationContext) -> RouteTable
	) {
		val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
		assertThat(threads.isThreadAllocatedMemorySupported, name = "thread allocation measurement").isTrue()
		threads.isThreadAllocatedMemoryEnabled = true
		val threadId = Thread.currentThread().threadId()

		repeat(ROUNDS) { round ->
			val ctx = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
			ctx.getInOuts()
			val bytesBefore = threads.getThreadAllocatedBytes(threadId)
			val start = System.nanoTime()
			val table = build(ctx)
			val millis = (System.nanoTime() - start) / NANOS_PER_MILLI
			val bytes = threads.getThreadAllocatedBytes(threadId) - bytesBefore
			val counts = counts(table)
			// stdout, not the logger: test logging is WARN-only, and the numbers belong in the JUnit XML.
			println(
				"$label round $round: build ${"%.1f".format(java.util.Locale.ROOT, millis)} ms, " +
					"allocated $bytes B; elementary pairs/entries/sections ${counts.subList(0, 3)}, " +
					"through pairs/found/entries/sections ${counts.subList(3, 7)}"
			)
			assertThat(
				millis,
				name = "round $round build millis (tripwire)"
			).isLessThanOrEqualTo(BUILD_TRIPWIRE_MILLIS.toDouble())
			assertThat(counts, name = "round $round counts").isEqualTo(pinned)
		}
	}
}
