/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP4.5 (#1471): the frozen route table equals the navigator's answer.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.NodeCell
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.pathfinding.PathCostFunctions
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.util.DynamicWrapperUtils
import cz.vutbr.fit.interlockSim.util.cellsOfType
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import cz.vutbr.fit.interlockSim.util.switchesByStableName
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The route table of Issue #1471 against its oracle, on vyhybna, Červený Újezd and Praha hl.n.:
 * every tabled pair equals, in content and order, what the context's navigator answers through
 * [TopologyNavigator.findAllSwitchConstrainedPaths], the call `reservePath` reads. Runs in
 * `commonTest`, so every pin also holds on linuxX64.
 */
class RouteTableNavigatorEquivalenceTest : CommonKoinTestBase() {
	private class Loaded(
		val context: DefaultSimulationContext,
		val navigator: TopologyNavigator,
		val table: RouteTable
	) {
		val sectionId = sectionIdsOf(context)

		fun idOf(section: TrackSection): String = checkNotNull(sectionId[section]) { "$section has no sectionId" }

		fun idsOf(path: List<TrackSection>): List<String> = path.map(::idOf)
	}

	private fun load(xml: String): Loaded {
		val ctx = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		ctx.getInOuts() // initialize the dynamic wrappers
		return Loaded(ctx, ctx.getRoutingServices().getTopologyNavigator(), RouteTableBuilder.build(ctx))
	}

	private val allStations: List<String>
		get() =
			listOf(
				NetworkResources.VYHYBNA_XML,
				NetworkResources.CERVENY_UJEZD_XML,
				NetworkResources.PRAHA_HLAVNI_NADRAZI_XML
			)

	private fun found(lookup: RouteLookup?): List<RouteTableEntry> = (lookup as RouteLookup.Found).routes

	private fun elementaryEntries(table: RouteTable): List<RouteTableEntry> = table.routes.values.flatMap(::found)

	private fun throughEntries(table: RouteTable): List<RouteTableEntry> =
		table.throughRoutes.values
			.filterIsInstance<RouteLookup.Found>()
			.flatMap { it.routes }

	@Test
	fun everyOrderedInOutPairEqualsTheNavigatorInContentAndOrder() {
		for (xml in allStations) {
			val loaded = load(xml)
			val inOuts = loaded.context.getInOuts().toList()
			val expectedPairs = mutableSetOf<RoutePair>()
			for (from in inOuts) {
				for (to in inOuts) {
					if (from === to) continue
					val pair = RoutePair(nameOf(from), nameOf(to))
					expectedPairs += pair
					val oracle =
						loaded.navigator
							.findAllSwitchConstrainedPaths(from, to, DEFAULT_MAX_PATH_DEPTH)
							.map(loaded::idsOf)
					val lookup = loaded.table.throughLookup(pair.fromName, pair.toName)
					if (oracle.isEmpty()) {
						assertThat(lookup, name = "$xml $pair").isEqualTo(RouteLookup.NoRoute)
					} else {
						assertThat(found(lookup).map { it.sectionIds }, name = "$xml $pair").isEqualTo(oracle)
					}
				}
			}
			assertThat(loaded.table.throughRoutes.keys, name = "$xml through pairs").isEqualTo(expectedPairs)
		}
	}

	@Test
	fun everyElementaryPairEqualsTheForwardFilteredNavigatorAnswer() {
		for (xml in allStations) {
			val loaded = load(xml)
			val ctx = loaded.context
			val discovery = ReservationTargetDiscovery(loaded.navigator, ctx)
			val starts = ctx.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>() + ctx.getInOuts()
			val oracle = mutableMapOf<RoutePair, List<List<String>>>()
			for (start in starts) {
				val (dynamicStart, forward) = discovery.resolveForwardSection(start, "test", warnOnMiss = false) ?: continue
				for (target in discovery.findNextSemaphoresVia(dynamicStart, forward)) {
					val paths =
						loaded.navigator
							.findAllSwitchConstrainedPaths(dynamicStart, target, DEFAULT_MAX_PATH_DEPTH)
							.filter { it.isNotEmpty() && it.first() == forward }
					if (paths.isNotEmpty()) oracle[RoutePair(nameOf(start), nameOf(target))] = paths.map(loaded::idsOf)
				}
			}
			assertThat(loaded.table.pairs, name = "$xml elementary pairs").isEqualTo(oracle.keys)
			for ((pair, paths) in oracle) {
				assertThat(found(loaded.table.lookup(pair.fromName, pair.toName)).map { it.sectionIds }, name = "$xml $pair")
					.isEqualTo(paths)
			}
		}
	}

	@Test
	fun elementaryRouteKeysEqualTheConflictingRoutesTable() {
		for (xml in allStations) {
			val loaded = load(xml)
			val conflictKeys = ConflictingRoutesTable.derive(loaded.context, loaded.navigator).routes.map { it.key }
			val tableKeys = elementaryEntries(loaded.table).map { it.routeKey }
			assertThat(tableKeys.sortedBy { it }, name = "$xml route keys").isEqualTo(conflictKeys)
		}
	}

	@Test
	fun buildingTheTableTwiceOnPrahaGivesStructurallyEqualTables() {
		val first = load(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML).table
		val second = load(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML).table

		assertThat(second, name = "second build").isEqualTo(first)
		assertThat(second.routes.keys.toList(), name = "elementary pair order").isEqualTo(first.routes.keys.toList())
		assertThat(second.throughRoutes.keys.toList(), name = "through pair order")
			.isEqualTo(first.throughRoutes.keys.toList())
	}

	@Test
	fun routeKeyIsNullExactlyOnThroughEntries() {
		for (xml in allStations) {
			val table = load(xml).table
			assertThat(elementaryEntries(table).all { it.routeKey != null }, name = "$xml elementary keys").isTrue()
			assertThat(throughEntries(table).all { it.routeKey == null }, name = "$xml through keys").isTrue()
		}
	}

	@Test
	fun sectionCostsFollowTheTravelTimeWalk() {
		for (xml in allStations) {
			val loaded = load(xml)
			val inOutsByName = loaded.context.getInOuts().associateBy { nameOf(it) }
			for ((pair, lookup) in loaded.table.throughRoutes) {
				if (lookup !is RouteLookup.Found) continue
				val from = inOutsByName.getValue(pair.fromName)
				val paths =
					loaded.navigator.findAllSwitchConstrainedPaths(
						from,
						inOutsByName.getValue(pair.toName),
						DEFAULT_MAX_PATH_DEPTH
					)
				for ((path, entry) in paths.zip(lookup.routes)) {
					assertThat(entry.sectionCosts.size, name = "$xml $pair cost count").isEqualTo(entry.sectionIds.size)
					var at: PathSeparator = from
					for ((section, cost) in path.zip(entry.sectionCosts)) {
						assertThat(cost.sectionId, name = "$xml $pair id").isEqualTo(loaded.idOf(section))
						assertThat(cost.lengthMetres, name = "$xml $pair length").isEqualTo(section.length())
						assertThat(cost.maxSpeedMps, name = "$xml $pair speed").isEqualTo(section.maxSpeed(at))
						assertThat(cost.seconds, name = "$xml $pair seconds")
							.isEqualTo(PathCostFunctions.BY_TRAVEL_TIME.cost(section, at))
						at = section.getSecondEnd(at)
					}
				}
			}
			for (entry in elementaryEntries(loaded.table)) {
				assertThat(entry.sectionCosts.map { it.sectionId }, name = "$xml ${entry.routeKey} cost ids")
					.isEqualTo(entry.sectionIds)
			}
		}
	}

	@Test
	fun switchSettingsAreTheKeySwitchesInTravelOrder() {
		for (xml in allStations) {
			val loaded = load(xml)
			val stableName =
				loaded.context
					.getRailWayNetGrid()
					.switchesByStableName()
					.associate { (name, switch) -> switch to name }
			val sectionEnds =
				loaded.sectionId.entries.associate { (block, id) ->
					id to block.ends().map { loaded.context.toDynamic(it) }.toSet()
				}
			for (entry in elementaryEntries(loaded.table)) {
				val settings = entry.switchSettings.associate { it.switchName to it.conf }
				assertThat(routeKeyOf(entry.fromName, entry.toName, settings), name = "$xml key from settings")
					.isEqualTo(entry.routeKey)
				// Travel order: each switch joins two consecutive sections of the route, in route order.
				val joins =
					entry.sectionIds.zipWithNext().mapNotNull { (a, b) ->
						val shared = sectionEnds.getValue(a) intersect sectionEnds.getValue(b)
						shared.filterIsInstance<DynamicRailSwitch>().singleOrNull()?.let(stableName::get)
					}
				assertThat(entry.switchSettings.map { it.switchName }, name = "$xml ${entry.routeKey} order")
					.isEqualTo(joins.filter { it in settings })
			}
		}
	}

	@Test
	fun signalNamesAreTheEndSignalOfAnElementaryRoute() {
		for (xml in allStations) {
			val loaded = load(xml)
			val inOutNames =
				loaded.context
					.getInOuts()
					.map { nameOf(it) }
					.toSet()
			for (entry in elementaryEntries(loaded.table)) {
				val expected = if (entry.toName in inOutNames) emptyList() else listOf(entry.toName)
				assertThat(entry.signalNames, name = "$xml ${entry.routeKey} signals").isEqualTo(expected)
			}
			for (entry in throughEntries(loaded.table)) {
				assertThat(entry.signalNames.none { it in inOutNames }, name = "$xml through signals").isTrue()
			}
		}
	}

	@Test
	fun elementaryRoutesCrossAtMostOnePlatformTrack() {
		for (xml in allStations) {
			val loaded = load(xml)
			val platformById = Station.from(loaded.context).platformTracks.associate { it.id to it.name }
			val entries = elementaryEntries(loaded.table)
			for (entry in entries) {
				val crossed = entry.sectionIds.mapNotNull(platformById::get)
				assertThat(crossed.size, name = "$xml ${entry.routeKey} platform tracks").isLessThanOrEqualTo(1)
				assertThat(entry.stationTrackName, name = "$xml ${entry.routeKey} station track")
					.isEqualTo(crossed.firstOrNull())
			}
			assertThat(entries.count { it.stationTrackName != null }, name = "$xml routes over a platform track")
				.isGreaterThan(0)
			for (entry in throughEntries(loaded.table)) {
				assertThat(entry.stationTrackName, name = "$xml through station track")
					.isEqualTo(entry.sectionIds.firstNotNullOfOrNull(platformById::get))
			}
		}
	}

	@Test
	fun pairCountsArePinned() {
		val pins =
			mapOf(
				NetworkResources.VYHYBNA_XML to listOf(10, 10, 2, 2, 4),
				NetworkResources.CERVENY_UJEZD_XML to listOf(36, 36, 12, 8, 32),
				NetworkResources.PRAHA_HLAVNI_NADRAZI_XML to listOf(91, 132, 110, 30, 216)
			)
		for ((xml, pin) in pins) {
			val table = load(xml).table
			val counts =
				listOf(
					table.routes.size,
					elementaryEntries(table).size,
					table.throughRoutes.size,
					table.throughRoutes.values.count { it is RouteLookup.Found },
					throughEntries(table).size
				)
			assertThat(counts, name = "$xml [pairs, entries, through pairs, through found, through entries]")
				.isEqualTo(pin)
		}
	}

	@Test
	fun mapsIterateInNameOrder() {
		for (xml in allStations) {
			val table = load(xml).table
			for (keys in listOf(table.routes.keys.toList(), table.throughRoutes.keys.toList())) {
				assertThat(keys, name = "$xml key order")
					.isEqualTo(keys.sortedWith(compareBy<RoutePair> { it.fromName }.thenBy { it.toName }))
			}
		}
	}

	@Test
	fun untabledPairLooksUpAsNull() {
		val table = load(NetworkResources.VYHYBNA_XML).table
		assertThat(table.lookup("no-such-signal", "A"), name = "unknown start").isNull()
		assertThat(table.lookup("A", "B"), name = "InOut pair is no elementary pair").isNull()
		assertThat(table.throughLookup("A", "B"), name = "through A→B").isNotNull()
		assertThat(table.throughLookup("zA", "doB1"), name = "signal pair is no through pair").isNull()
		assertThat(table.lookup("zA", "doB1"), name = "zA→doB1").isNotNull()
		assertThat(table.pairs, name = "pairs").isNotEmpty()
	}

	private fun nameOf(separator: PathSeparator): String =
		(DynamicWrapperUtils.unwrapToStatic(separator) as NodeCell).getName()
}
