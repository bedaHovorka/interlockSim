/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP8.3 (#1592): the conflicting-routes table as a value view in `ports`.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.ConflictType
import cz.vutbr.fit.interlockSim.ports.ConflictingRoutePair
import cz.vutbr.fit.interlockSim.ports.ModelStatus
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.SectionCrossing
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Issue #1592: the public entry [buildConflictingRoutesView] maps the `internal` [ConflictingRoutesTable] to the
 * value view of `ports` row by row, with every section named by its `sectionId` and every route key a
 * `RouteTableEntry.routeKey` of the same network. Runs in `commonTest`, so every case also holds on linuxX64.
 */
class BuildConflictingRoutesViewTest : CommonKoinTestBase() {
	private fun load(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

	private val allNetworks: List<Pair<String, String>>
		get() =
			listOf(
				"vyhybna" to NetworkResources.VYHYBNA_XML,
				"Červený Újezd" to NetworkResources.CERVENY_UJEZD_XML,
				"Praha fixture" to NetworkResources.PRAHA_HLAVNI_NADRAZI_XML,
				"Praha Station" to NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML
			)

	@Test
	fun theViewEqualsTheDerivedTableRowByRowWithSectionIds() {
		for ((network, xml) in allNetworks) {
			val context = load(xml)
			val table = ConflictingRoutesTable.derive(context, DefaultTopologyNavigator(context))
			val sectionIdOf = sectionIdsOf(context).entries.associate { BlockIdentity.stableBlockId(it.key) to it.value }

			val view = buildConflictingRoutesView(context)

			val expected =
				table.rows.map { row ->
					ConflictingRoutePair(
						routeA = row.routeA,
						routeB = row.routeB,
						types = row.types,
						sharedSectionIds = row.sharedSections.map(sectionIdOf::getValue).sorted(),
						switches = row.switches,
						crossings =
							row.crossings
								.map { (x, y) -> listOf(sectionIdOf.getValue(x), sectionIdOf.getValue(y)).sorted() }
								.map { SectionCrossing(it[0], it[1]) }
								.sortedWith(compareBy<SectionCrossing> { it.firstSectionId }.thenBy { it.secondSectionId }),
						enforced = row.enforced,
						lineTrack = row.lineTrack
					)
				}
			assertThat(view.rows, name = "$network rows").isEqualTo(expected)
			assertThat(view.rows, name = "$network rows").isNotEmpty()
			assertThat(view.notModelled, name = "$network table-level marks")
				.isEqualTo(mapOf(ConflictType.FLANK to ModelStatus.NOT_MODELLED, ConflictType.OVERLAP to ModelStatus.NOT_MODELLED))
			val sectionIds = sectionIdOf.values.toSet()
			for (row in view.rows) {
				val named = row.sharedSectionIds + row.crossings.flatMap { listOf(it.firstSectionId, it.secondSectionId) }
				assertThat(sectionIds.containsAll(named), name = "$network sections of ${row.pairKey} are sectionIds")
					.isTrue()
			}
		}
	}

	@Test
	fun everyRouteKeyOfTheViewIsARouteKeyOfTheRouteTable() {
		for ((network, xml) in allNetworks) {
			val context = load(xml)
			val routeKeys =
				buildRouteTable(context)
					.routes.values
					.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
					.mapNotNull { it.routeKey }
					.toSet()

			val view = buildConflictingRoutesView(context)

			val viewKeys = view.rows.flatMap { listOf(it.routeA, it.routeB) }.toSet()
			assertThat(viewKeys - routeKeys, name = "$network view keys not in the route table").isEmpty()
		}
	}

	@Test
	fun theNotEnforcedMarkIsReadableThroughTheView() {
		val cu = buildConflictingRoutesView(load(NetworkResources.CERVENY_UJEZD_XML))
		assertThat(cu.notEnforcedRows.size, name = "Červený Újezd not-enforced rows").isEqualTo(CU_NOT_ENFORCED_ROWS)
		for (row in cu.notEnforcedRows) {
			assertThat(row.types, name = "types of ${row.pairKey}").isEqualTo(setOf(ConflictType.CROSSING))
			assertThat(row.crossings, name = "crossings of ${row.pairKey}").isNotEmpty()
			assertThat(row.enforced || row.lineTrack, name = "flags of ${row.pairKey}").isEqualTo(false)
		}
		assertThat(cu.rows.filter { !it.enforced }, name = "every unenforced row").isEqualTo(cu.notEnforcedRows)

		for ((network, xml) in allNetworks.filter { it.first != "Červený Újezd" }) {
			assertThat(buildConflictingRoutesView(load(xml)).notEnforcedRows, name = "$network not-enforced rows")
				.isEmpty()
		}
	}

	@Test
	fun conflictBetweenAnswersEitherOrder() {
		val view = buildConflictingRoutesView(load(NetworkResources.VYHYBNA_XML))
		for (row in view.rows) {
			assertThat(view.conflictBetween(row.routeA, row.routeB), name = row.pairKey).isEqualTo(row)
			assertThat(view.conflictBetween(row.routeB, row.routeA), name = "${row.pairKey} reversed").isEqualTo(row)
		}
		// A successor pair of the vyhybna hand table is no conflict.
		assertThat(view.conflictBetween("A→zA[]", "zA→doB1[vA:MAIN]"), name = "successor pair").isNull()
	}

	@Test
	fun twoBuildsOfOneNetworkGiveEqualViews() {
		for ((network, xml) in allNetworks) {
			val context = load(xml)
			assertThat(buildConflictingRoutesView(context), name = "$network, one context")
				.isEqualTo(buildConflictingRoutesView(context))
			assertThat(buildConflictingRoutesView(load(xml)), name = "$network, two contexts")
				.isEqualTo(buildConflictingRoutesView(context))
		}
	}

	private companion object {
		/** The (c)-only rows of the two scissors diamonds (spec #1487, finding F1). */
		const val CU_NOT_ENFORCED_ROWS = 32
	}
}
