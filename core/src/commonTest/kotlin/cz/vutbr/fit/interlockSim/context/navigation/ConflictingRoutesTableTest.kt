/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP8.2 (#1535): the conflicting-routes table (nepřátelské jízdní cesty), spec #1487.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.hasMessage
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.ports.ConflictType
import cz.vutbr.fit.interlockSim.ports.ModelStatus
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.DynamicWrapperUtils
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.util.cellsOfType
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The conflicting-routes table derived from the static topology (#1535, spec #1487): the vyhybna
 * hand table, the reference values of the `routes.py` oracle for Červený Újezd and Praha hl.n., and
 * the properties of the relation. Runs in `commonTest`, so every pin also holds on linuxX64.
 */
class ConflictingRoutesTableTest : CommonKoinTestBase() {
	private class Loaded(
		val context: DefaultSimulationContext,
		val table: ConflictingRoutesTable
	)

	private fun load(xml: String): Loaded {
		val ctx = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		ctx.getInOuts() // initialize the dynamic wrappers
		return Loaded(ctx, ConflictingRoutesTable.derive(ctx, DefaultTopologyNavigator(ctx)))
	}

	private val allStations: List<String>
		get() =
			listOf(
				NetworkResources.VYHYBNA_XML,
				NetworkResources.CERVENY_UJEZD_XML,
				NetworkResources.PRAHA_HLAVNI_NADRAZI_XML
			)

	private fun codes(types: Set<ConflictType>): String = types.map { it.code }.sorted().joinToString(",")

	private fun histogram(table: ConflictingRoutesTable): Map<String, Int> =
		table.rows.groupingBy { codes(it.types) }.eachCount()

	// ── vyhybna: the hand-derived table (spec #1487 Section 4) ──────────────────────────────

	private class HandRoute(
		val key: String,
		val sections: List<String>
	)

	private class HandRow(
		val first: String,
		val second: String,
		val types: String,
		val switches: List<String>,
		val lineTrack: Boolean
	)

	@Test
	fun vyhybnaTableEqualsHandDerivedTable() {
		val table = load(NetworkResources.VYHYBNA_XML).table

		assertThat(
			table.routes.map {
				it.key
			},
			name = "route keys"
		).containsExactly(*HAND_ROUTES.map { it.key }.sorted().toTypedArray())
		for (hand in HAND_ROUTES) {
			val route = table.routes.single { it.key == hand.key }
			assertThat(route.sections, name = "sections of ${hand.key}").isEqualTo(hand.sections)
		}

		val sectionsOf = HAND_ROUTES.associate { it.key to it.sections }
		val expected = HAND_ROWS.map { handRow(it, sectionsOf) }.sortedBy { it.pairKey }
		assertThat(table.rows, name = "vyhybna rows").isEqualTo(expected)
		assertThat(histogram(table), name = "vyhybna histogram").isEqualTo(mapOf("a,d" to 10, "a,b" to 4, "a,b,d" to 4))

		// Not conflicts: the successor pairs and the simultaneous entries onto different tracks.
		for ((a, b) in NON_CONFLICT_PAIRS) {
			assertThat(table.conflictBetween(a, b), name = "$a / $b").isNull()
		}
	}

	// ── Properties of the relation ──────────────────────────────────────────────────────────

	@Test
	fun relationIsSymmetricAndIrreflexive() {
		for (xml in allStations) {
			val table = load(xml).table
			for (r1 in table.routes) {
				assertThat(table.conflictBetween(r1.key, r1.key), name = "${r1.key} with itself").isNull()
				for (r2 in table.routes) {
					assertThat(table.conflictBetween(r1.key, r2.key), name = "${r1.key} / ${r2.key}")
						.isEqualTo(table.conflictBetween(r2.key, r1.key))
				}
			}
			for (row in table.rows) {
				assertThat(row.routeA < row.routeB, name = "ordered pair ${row.pairKey}").isTrue()
			}
		}
	}

	@Test
	fun sharedTrackSectionImpliesConflict() {
		for (xml in listOf(NetworkResources.CERVENY_UJEZD_XML, NetworkResources.PRAHA_HLAVNI_NADRAZI_XML)) {
			val table = load(xml).table
			forEachPair(table) { r1, r2 ->
				val entry1 = r1.sections.zip(r1.entries).toMap()
				val entry2 = r2.sections.zip(r2.entries).toMap()
				val shared = entry1.keys.intersect(entry2.keys)
				val row = table.conflictBetween(r1.key, r2.key)
				if (shared.isNotEmpty()) {
					assertThat(row, name = "${r1.key} / ${r2.key} share $shared").isNotNull()
					assertThat(ConflictType.SHARED_SECTION in row!!.types, name = "(a) ${row.pairKey}").isTrue()
					assertThat(row.sharedSections, name = "shared sections ${row.pairKey}").isEqualTo(shared.sorted())
					val opposite = shared.any { entry1.getValue(it) != entry2.getValue(it) }
					assertThat(ConflictType.OPPOSING in row.types, name = "(d) ${row.pairKey}").isEqualTo(opposite)
				} else if (row != null) {
					assertThat(ConflictType.SHARED_SECTION in row.types, name = "no (a) ${row.pairKey}").isFalse()
				}
			}
		}
		// A hand-named head-on pair: both routes run into station track 30 (e30-w30), from opposite ends.
		val cu = load(NetworkResources.CERVENY_UJEZD_XML).table
		val eastbound = cu.routes.single { it.from == "homeW1" && it.to == "e30" }
		val westbound = cu.routes.single { it.from == "homeE1" && it.to == "w30" }
		val headOn = cu.conflictBetween(eastbound.key, westbound.key)
		assertThat(headOn?.types, name = "head-on into track 30")
			.isEqualTo(setOf(ConflictType.SHARED_SECTION, ConflictType.OPPOSING))
		assertThat(headOn?.sharedSections, name = "head-on shared section").isEqualTo(listOf("e30-w30"))
	}

	@Test
	fun routeEntriesFollowTheSectionEndsOfTheGrid() {
		// Independent of the table: the end cells of each section are read off the graph, and the
		// route's start and end cells off the grid.
		for (xml in allStations) {
			val loaded = load(xml)
			val graph = loaded.context.getGraph()
			val endsOf = mutableMapOf<String, MutableSet<Point>>()
			for (node in graph.nodeSet()) {
				for (block in graph.assignedEdges(node).values) {
					endsOf.getOrPut(BlockIdentity.stableBlockId(block)) { mutableSetOf() }.add(node)
				}
			}
			val cellOf =
				loaded.context
					.getRailWayNetGrid()
					.filter { it.value is PathSeparator }
					.associate { nameOf(it.value as PathSeparator) to it.key }
			for (route in loaded.table.routes) {
				val exits = route.entries.drop(1) + cellOf.getValue(route.to)
				assertThat(route.entries.first(), name = "start cell of ${route.key}").isEqualTo(cellOf.getValue(route.from))
				for ((i, section) in route.sections.withIndex()) {
					assertThat(endsOf.getValue(section), name = "ends of $section in ${route.key}")
						.isEqualTo(setOf(route.entries[i], exits[i]))
				}
			}
		}
	}

	@Test
	fun differentSwitchPositionsImplyConflict() {
		for (xml in allStations) {
			val table = load(xml).table
			forEachPair(table) { r1, r2 ->
				val differing = r1.switches.keys.filter { it in r2.switches && r1.switches[it] != r2.switches[it] }
				val row = table.conflictBetween(r1.key, r2.key)
				if (differing.isNotEmpty()) {
					assertThat(row, name = "${r1.key} / ${r2.key} differ on $differing").isNotNull()
					assertThat(ConflictType.SWITCH_POSITION in row!!.types, name = "(b) ${row.pairKey}").isTrue()
					// (b) never stands alone in this model: the common leg is a shared section.
					assertThat(ConflictType.SHARED_SECTION in row.types, name = "(b) with (a) ${row.pairKey}").isTrue()
					assertThat(row.switches.map { it.substringBefore(':') }, name = "switches ${row.pairKey}")
						.isEqualTo(differing.sorted())
				} else if (row != null) {
					assertThat(ConflictType.SWITCH_POSITION in row.types, name = "no (b) ${row.pairKey}").isFalse()
				}
			}
		}
	}

	@Test
	fun successorPairIsNotAConflict() {
		for (xml in allStations) {
			val table = load(xml).table
			var successors = 0
			forEachPair(table) { r1, r2 ->
				if (r1.to == r2.from && !r1.toIsInOut) {
					successors++
					assertThat(table.conflictBetween(r1.key, r2.key), name = "successor ${r1.key} -> ${r2.key}").isNull()
				}
			}
			assertThat(successors > 0, name = "the station has successor pairs").isTrue()
		}
	}

	@Test
	fun pairCountIsPinned() {
		val cu = load(NetworkResources.CERVENY_UJEZD_XML).table
		assertThat(cu.routes.size, name = "Červený Újezd routes").isEqualTo(CU_ROUTES)
		assertThat(cu.rows.size, name = "Červený Újezd pairs").isEqualTo(CU_PAIRS)
		assertThat(histogram(cu), name = "Červený Újezd histogram")
			.isEqualTo(mapOf("a,b" to 80, "a,b,d" to 80, "a,d" to 48, "c" to 32))

		val praha = load(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML).table
		assertThat(praha.routes.size, name = "Praha routes").isEqualTo(PRAHA_ROUTES)
		assertThat(praha.rows.size, name = "Praha pairs").isEqualTo(PRAHA_PAIRS)
		assertThat(histogram(praha), name = "Praha histogram")
			.isEqualTo(mapOf("a,b" to 574, "a,b,d" to 460, "a,d" to 190))
		val alternatives = alternativeCounts(praha).filterValues { it > 1 }
		assertThat(alternatives.size, name = "Praha (from, to) pairs with alternative routes: $alternatives")
			.isEqualTo(PRAHA_ALTERNATIVE_PAIRS)

		val vyhybna = load(NetworkResources.VYHYBNA_XML).table
		assertThat(alternativeCounts(vyhybna).values.all { it == 1 }, name = "vyhybna").isTrue()
		assertThat(alternativeCounts(cu).values.all { it == 1 }, name = "Červený Újezd").isTrue()
	}

	/**
	 * The Station variant `praha-hlavni-nadrazi-station.xml`, the network of `prahaHlavniNadrazi`,
	 * `prahaHlavniNadraziAI` and the #1489 timetable (Issue #1592, open point O-f of #1488). The pins
	 * above are for the `:core-test` fixture; these are for the runtime asset. Second derivation: an
	 * independent script over the XML geometry, outside the repository (PR of #1592).
	 */
	@Test
	fun stationVariantOfPrahaIsPinned() {
		val station = load(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML).table
		assertThat(station.routes.size, name = "Praha Station routes").isEqualTo(STATION_ROUTES)
		assertThat(station.rows.size, name = "Praha Station pairs").isEqualTo(STATION_PAIRS)
		assertThat(histogram(station), name = "Praha Station histogram").isEqualTo(STATION_HISTOGRAM)
		val alternatives = alternativeCounts(station).filterValues { it > 1 }
		assertThat(alternatives.size, name = "Praha Station (from, to) pairs with alternative routes: $alternatives")
			.isEqualTo(STATION_ALTERNATIVE_PAIRS)
		assertThat(station.crossingSectionPairs, name = "Praha Station crossing section pairs").isEmpty()
		assertThat(station.rows.filter { !it.enforced }, name = "Praha Station unenforced rows").isEmpty()
	}

	@Test
	fun flankAndOverlapAppearOnlyAsNotModelled() {
		for (xml in allStations) {
			val table = load(xml).table
			for (row in table.rows) {
				assertThat(row.types, name = "types ${row.pairKey}").doesNotContain(ConflictType.FLANK)
				assertThat(row.types, name = "types ${row.pairKey}").doesNotContain(ConflictType.OVERLAP)
				assertThat(row.types.isNotEmpty(), name = "non-empty types ${row.pairKey}").isTrue()
			}
			assertThat(table.notModelled, name = "table-level markers").isEqualTo(
				mapOf(ConflictType.FLANK to ModelStatus.NOT_MODELLED, ConflictType.OVERLAP to ModelStatus.NOT_MODELLED)
			)
		}
	}

	@Test
	fun scissorsDiamondsAreTypeCNotEnforced() {
		val cu = load(NetworkResources.CERVENY_UJEZD_XML).table
		assertThat(cu.crossingSectionPairs, name = "Červený Újezd crossing section pairs").containsExactly(*CU_CROSSINGS)
		val cOnly = cu.rows.filter { it.types == setOf(ConflictType.CROSSING) }
		assertThat(cOnly.size, name = "(c)-only rows").isEqualTo(CU_C_ONLY_ROWS)
		assertThat(cOnly.all { !it.enforced && !it.lineTrack && it.crossings.isNotEmpty() }, name = "NOT_ENFORCED").isTrue()
		assertThat(cu.rows.filter { !it.enforced }, name = "every unenforced row is (c)-only").isEqualTo(cOnly)
		// The two F1 examples of spec #1487. The spec names the first one by the signals it passes
		// (homeW1->w32, homeW2->w31); w31 and w32 face west, so eastbound trains pass them and the
		// routes end at e32 and e31. They share no section and no switch, yet cross on the diamond.
		for ((from1, to1, from2, to2) in listOf(
			listOf("homeW1", "e32", "homeW2", "e31"),
			listOf("w31", "west_entry_2", "homeW1", "e32")
		)) {
			val r1 = cu.routes.single { it.from == from1 && it.to == to1 }
			val r2 = cu.routes.single { it.from == from2 && it.to == to2 }
			val row = cu.conflictBetween(r1.key, r2.key)
			assertThat(row?.types, name = "F1 example ${r1.key} / ${r2.key}").isEqualTo(setOf(ConflictType.CROSSING))
			assertThat(row?.crossings, name = "F1 crossing").isEqualTo(listOf("vW1-vW4" to "vW2-vW3"))
		}

		for (xml in listOf(NetworkResources.VYHYBNA_XML, NetworkResources.PRAHA_HLAVNI_NADRAZI_XML)) {
			val table = load(xml).table
			assertThat(table.crossingSectionPairs, name = "crossings").isEmpty()
			assertThat(table.rows.filter { ConflictType.CROSSING in it.types }, name = "(c) rows").isEmpty()
		}
	}

	@Test
	fun segmentCrossingRuleHandlesDegenerateCases() {
		val nodes = listOf(Point(0, 0), Point(2, 2), Point(0, 2), Point(2, 0), Point(4, 4), Point(6, 6))

		// A proper X crossing.
		assertThat(
			findSectionCrossings(listOf(seg("p", 0, 0, 2, 2), seg("q", 0, 2, 2, 0)), nodes),
			name = "proper crossing"
		).containsExactly("p" to "q")
		// A shared end cell is not a crossing.
		assertThat(findSectionCrossings(listOf(seg("p", 0, 0, 2, 2), seg("q", 2, 2, 2, 0)), nodes), name = "shared end")
			.isEmpty()
		// Collinear but disjoint segments neither cross nor fail.
		assertThat(findSectionCrossings(listOf(seg("p", 0, 0, 2, 2), seg("q", 4, 4, 6, 6)), nodes), name = "disjoint")
			.isEmpty()
		// A collinear overlap is a derivation error.
		assertFailure {
			findSectionCrossings(listOf(seg("q", 2, 2, 6, 6), seg("p", 0, 0, 4, 4)), listOf(Point(0, 0), Point(6, 6)))
		}.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: track sections p and q overlap collinearly")
		// A section that passes through a node cell it does not end at is a derivation error.
		assertFailure {
			findSectionCrossings(listOf(seg("p", 0, 0, 4, 4)), listOf(Point(0, 0), Point(2, 2), Point(4, 4)))
		}.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: track section p passes through the node cell at (2,2)")
	}

	@Test
	fun derivationErrorsOfNamesKeysAndSwitchesAreReported() {
		requireDistinctSorted(listOf("a", "b", "c"), "track sections are named")
		assertFailure { requireDistinctSorted(listOf("a", "b", "b", "c", "c"), "track sections are named") }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: two track sections are named b")
		assertFailure { requireDistinctSorted(listOf("k", "k"), "routes have the key") }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: two routes have the key k")

		// SIMPLE_LEFT_TRUE, horizontal: merging leg F, main leg A, branch leg D.
		val switch = RailSwitch("vX", Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_LEFT_TRUE)
		assertThat(switchPosition(switch, Cell.Segment.F, Cell.Segment.A), name = "main").isEqualTo(RailSwitch.Conf.MAIN)
		assertThat(switchPosition(switch, Cell.Segment.D, Cell.Segment.F), name = "branch").isEqualTo(RailSwitch.Conf.BRANCH)
		assertFailure { switchPosition(switch, Cell.Segment.A, Cell.Segment.D) }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: switch vX joins no position from A to D")
		assertFailure { switchPosition(switch, null, Cell.Segment.D) }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: switch vX joins no position from null to D")

		val switches = mutableMapOf<String, RailSwitch.Conf>()
		recordRunningPosition(switches, "vX", RailSwitch.Conf.MAIN) { "from S1 to S2" }
		assertThat(switches, name = "recorded").isEqualTo(mapOf("vX" to RailSwitch.Conf.MAIN))
		assertFailure { recordRunningPosition(switches, "vX", RailSwitch.Conf.BRANCH) { "from S1 to S2" } }
			.isInstanceOf<IllegalStateException>()
			.hasMessage("Conflict table derivation error: the route from S1 to S2 runs over switch vX twice")
	}

	@Test
	fun routeSetEqualsDiscovery() {
		for (xml in allStations) {
			val loaded = load(xml)
			val ctx = loaded.context
			val discovery = ReservationTargetDiscovery(DefaultTopologyNavigator(ctx), ctx)
			val starts = ctx.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>() + ctx.getInOuts()
			val offered =
				starts
					.flatMap { start ->
						val (dynamicStart, forward) =
							discovery.resolveForwardSection(start, "test", warnOnMiss = false) ?: return@flatMap emptyList()
						discovery.findNextSemaphoresVia(dynamicStart, forward).map { nameOf(start) to nameOf(it) }
					}.toSet()
			assertThat(
				loaded.table.routes
					.map { it.from to it.to }
					.toSet(),
				name = "(from, to) set"
			).isEqualTo(offered)
		}
	}

	@Test
	fun routeAndPairKeysAreUniqueAndStable() {
		for (xml in allStations) {
			val first = load(xml)
			val table = first.table
			val keys = table.routes.map { it.key }
			assertThat(keys.toSet().size, name = "route keys unique").isEqualTo(keys.size)
			assertThat(keys, name = "route keys in String order").isEqualTo(keys.sorted())
			val pairKeys = table.rows.map { it.pairKey }
			assertThat(pairKeys.toSet().size, name = "pair keys unique").isEqualTo(pairKeys.size)
			assertThat(pairKeys, name = "pair keys in String order").isEqualTo(pairKeys.sorted())
			for (row in table.rows) {
				assertThat(row.pairKey, name = "pair key").isEqualTo("${row.routeA}|${row.routeB}")
			}
			for (route in table.routes) {
				val settings = route.switches.keys.toList()
				assertThat(settings, name = "switch order in ${route.key}").isEqualTo(settings.sorted())
				val suffix = route.switches.entries.joinToString(",") { "${it.key}:${it.value}" }
				assertThat(route.key, name = "key").isEqualTo("${route.from}→${route.to}[$suffix]")
			}
			assertThat(table.sectionNames.toSet().size, name = "section names unique").isEqualTo(table.sectionNames.size)
			assertThat(table.sectionNames, name = "section names").doesNotContain("unknown")
			assertThat(table.sectionNames.size, name = "every graph block is named")
				.isEqualTo(
					first.context
						.getGraph()
						.entrySet()
						.map { it.value }
						.toSet()
						.size
				)

			val second = load(xml).table
			assertThat(second.routes, name = "routes of a second load").isEqualTo(table.routes)
			assertThat(second.rows, name = "rows of a second load").isEqualTo(table.rows)
		}
	}

	@Test
	fun twoLegSwitchIsNotInTheRouteKey() {
		val loaded = load(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML)
		val sw90 =
			loaded.context
				.getRailWayNetGrid()
				.cellsOfType<DynamicRailSwitch>()
				.single { it.name == TWO_LEG_SWITCH }
		val location = loaded.context.getRailWayNetGrid().getLocation(sw90)!!
		assertThat(
			loaded.context
				.getGraph()
				.assignedEdges(location)
				.size,
			name = "$TWO_LEG_SWITCH legs"
		).isEqualTo(2)
		val over = loaded.table.routes.filter { route -> route.sections.any { TWO_LEG_SWITCH in it.split('-') } }
		assertThat(over.isNotEmpty(), name = "routes over $TWO_LEG_SWITCH").isTrue()
		for (route in loaded.table.routes) {
			assertThat(route.switches.keys, name = "switches of ${route.key}").doesNotContain(TWO_LEG_SWITCH)
		}
	}

	/** The number of routes per (from, to) pair. */
	private fun alternativeCounts(table: ConflictingRoutesTable): Map<Pair<String, String>, Int> =
		table.routes.groupingBy { it.from to it.to }.eachCount()

	/** The expected row of the hand table for one `HandRow`, with the pair in String order. */
	private fun handRow(
		hand: HandRow,
		sectionsOf: Map<String, List<String>>
	): ConflictRow {
		val (a, b) = listOf(hand.first, hand.second).sorted()
		return ConflictRow(
			routeA = a,
			routeB = b,
			types =
				hand.types
					.split(",")
					.map { code -> ConflictType.entries.single { it.code == code[0] } }
					.toSet(),
			sharedSections = sectionsOf.getValue(a).intersect(sectionsOf.getValue(b).toSet()).sorted(),
			switches = hand.switches,
			crossings = emptyList(),
			enforced = true,
			lineTrack = hand.lineTrack
		)
	}

	private fun forEachPair(
		table: ConflictingRoutesTable,
		action: (TableRoute, TableRoute) -> Unit
	) {
		for (r1 in table.routes) {
			for (r2 in table.routes) {
				if (r1 !== r2) action(r1, r2)
			}
		}
	}

	private fun nameOf(separator: PathSeparator): String =
		(DynamicWrapperUtils.unwrapToStatic(separator) as NodeCell).getName()

	private fun seg(
		name: String,
		x1: Int,
		y1: Int,
		x2: Int,
		y2: Int
	): NamedSegment = NamedSegment(name, Point(x1, y1), Point(x2, y2))

	private companion object {
		const val A_ZA = "A→zA[]"
		const val ZA_DOB1 = "zA→doB1[vA:MAIN]"
		const val ZA_DOB2 = "zA→doB2[vA:BRANCH]"
		const val DOB1_B = "doB1→B[vB:MAIN]"
		const val DOB2_B = "doB2→B[vB:BRANCH]"
		const val B_ZB = "B→zB[]"
		const val ZB_DOA1 = "zB→doA1[vB:MAIN]"
		const val ZB_DOA2 = "zB→doA2[vB:BRANCH]"
		const val DOA1_A = "doA1→A[vA:MAIN]"
		const val DOA2_A = "doA2→A[vA:BRANCH]"

		val HAND_ROUTES =
			listOf(
				HandRoute(A_ZA, listOf("A-zA")),
				HandRoute(ZA_DOB1, listOf("vA-zA", "doA1-vA", "doA1-doB1")),
				HandRoute(ZA_DOB2, listOf("vA-zA", "doA2-vA", "doA2-doB2")),
				HandRoute(DOB1_B, listOf("doB1-vB", "vB-zB", "B-zB")),
				HandRoute(DOB2_B, listOf("doB2-vB", "vB-zB", "B-zB")),
				HandRoute(B_ZB, listOf("B-zB")),
				HandRoute(ZB_DOA1, listOf("vB-zB", "doB1-vB", "doA1-doB1")),
				HandRoute(ZB_DOA2, listOf("vB-zB", "doB2-vB", "doA2-doB2")),
				HandRoute(DOA1_A, listOf("doA1-vA", "vA-zA", "A-zA")),
				HandRoute(DOA2_A, listOf("doA2-vA", "vA-zA", "A-zA"))
			)

		private val VA = listOf("vA:MAIN/BRANCH")
		private val VA_REV = listOf("vA:BRANCH/MAIN")
		private val VB = listOf("vB:MAIN/BRANCH")
		private val VB_REV = listOf("vB:BRANCH/MAIN")

		/**
		 * The 18 rows of spec #1487 Section 4, in its order. `switches` is written for the pair in
		 * String order (routeA first): `vA:MAIN/BRANCH` means routeA needs MAIN and routeB BRANCH.
		 */
		val HAND_ROWS =
			listOf(
				HandRow(ZA_DOB1, ZA_DOB2, "a,b", VA, false), // 1 same entry, vA
				HandRow(ZB_DOA1, ZB_DOA2, "a,b", VB, false), // 2 same entry, vB
				HandRow(DOA1_A, DOA2_A, "a,b", VA, false), // 3 same exit, vA
				HandRow(DOB1_B, DOB2_B, "a,b", VB, false), // 4 same exit, vB
				HandRow(ZA_DOB1, ZB_DOA1, "a,d", emptyList(), false), // 5 head-on into track 1
				HandRow(ZA_DOB2, ZB_DOA2, "a,d", emptyList(), false), // 6 head-on into track 2
				HandRow(ZA_DOB1, DOA1_A, "a,d", emptyList(), false), // 7 west throat, track 1
				HandRow(ZA_DOB2, DOA2_A, "a,d", emptyList(), false), // 8 west throat, track 2
				HandRow(ZA_DOB1, DOA2_A, "a,b,d", VA_REV, false), // 9 west throat, vA
				HandRow(ZA_DOB2, DOA1_A, "a,b,d", VA, false), // 10 west throat, vA
				HandRow(ZB_DOA1, DOB1_B, "a,d", emptyList(), false), // 11 east throat, track 1
				HandRow(ZB_DOA2, DOB2_B, "a,d", emptyList(), false), // 12 east throat, track 2
				HandRow(ZB_DOA1, DOB2_B, "a,b,d", VB_REV, false), // 13 east throat, vB
				HandRow(ZB_DOA2, DOB1_B, "a,b,d", VB, false), // 14 east throat, vB
				HandRow(A_ZA, DOA1_A, "a,d", emptyList(), true), // 15 line track
				HandRow(A_ZA, DOA2_A, "a,d", emptyList(), true), // 16 line track
				HandRow(B_ZB, DOB1_B, "a,d", emptyList(), true), // 17 line track
				HandRow(B_ZB, DOB2_B, "a,d", emptyList(), true) // 18 line track
			)

		/** Reference values of the `routes.py` oracle (spec #1487 Section 4). */
		const val CU_ROUTES = 36
		const val CU_PAIRS = 240
		const val CU_C_ONLY_ROWS = 32
		val CU_CROSSINGS =
			arrayOf("vW1-vW4" to "vW2-vW3", "vE1-vE4" to "vE2-vE3")
				.sortedWith(
					compareBy<Pair<String, String>> { it.first }.thenBy { it.second }
				).toTypedArray()
		const val PRAHA_ROUTES = 132
		const val PRAHA_PAIRS = 1224
		const val PRAHA_ALTERNATIVE_PAIRS = 32
		const val TWO_LEG_SWITCH = "SW90"

		/**
		 * The Station variant of Praha (Issue #1592), second-derived by an independent script over the XML
		 * geometry (109 sections, 0 crossing section pairs); the same script reproduces every pin above.
		 */
		const val STATION_ROUTES = 143
		const val STATION_PAIRS = 2100
		val STATION_HISTOGRAM = mapOf("a,b" to 930, "a,b,d" to 930, "a,d" to 240)
		const val STATION_ALTERNATIVE_PAIRS = 44

		/** Vyhybna pairs the hand table marks as no conflict: successors and different-tracks entries. */
		val NON_CONFLICT_PAIRS =
			listOf(
				A_ZA to ZA_DOB1,
				A_ZA to ZA_DOB2,
				ZA_DOB1 to DOB1_B,
				ZA_DOB2 to DOB2_B,
				B_ZB to ZB_DOA1,
				B_ZB to ZB_DOA2,
				ZB_DOA1 to DOA1_A,
				ZB_DOA2 to DOA2_A,
				ZA_DOB1 to ZB_DOA2,
				ZA_DOB2 to ZB_DOA1
			)
	}
}
