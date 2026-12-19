/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.buildConflictingRoutesView
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The R40 count (Issue #1616) on the real conflicting-routes view of #1592, read through its public entry: a
 * hand-built state on Červený Újezd counts one episode per kind; vyhybna and both Praha networks have no such pair,
 * so their count is 0 whatever happens.
 */
class ConflictOverlapCountOnNetworksTest : CommonKoinTestBase() {
	private fun load(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked().also { it.getInOuts() }

	@Test
	fun bothRoutesOfANotEnforcedPairOfCervenyUjezdLiveAtOnceCountOne() {
		val view = buildConflictingRoutesView(load(NetworkResources.CERVENY_UJEZD_XML))
		val pair = view.notEnforcedRows.first()
		val counter = conflictOverlapCounterOf(view)

		view.routeSectionIds.getValue(pair.routeA).forEach { counter.onReserved(it, "T1", 100.0) }
		view.routeSectionIds.getValue(pair.routeB).forEach { counter.onReserved(it, "T2", 101.0) }
		view.routeSectionIds.getValue(pair.routeB).forEach { counter.onReleased(it, "T2", 101.5) }

		val figures = counter.figures(liveEpisodesAt = 200.0).notEnforcedRoutePairs
		assertThat(figures.episodes, name = "episodes of ${pair.pairKey}").isEqualTo(1)
		assertThat(figures.longestEpisodeSeconds, name = "an overlap shorter than one control period").isEqualTo(0.5)
		assertThat(figures.episodesByPair, name = "pairs").isEqualTo(mapOf(pair.pairKey to 1))
	}

	@Test
	fun bothSectionsOfTheCervenyUjezdScissorsOccupiedAtOnceCountOne() {
		val view = buildConflictingRoutesView(load(NetworkResources.CERVENY_UJEZD_XML))
		val crossing = view.rows.flatMap { it.crossings }.first()
		val counter = conflictOverlapCounterOf(view)

		counter.onOccupied(crossing.firstSectionId, 10.0)
		counter.onOccupied(crossing.secondSectionId, 11.0)
		counter.onCleared(crossing.firstSectionId, 12.0)

		val figures = counter.figures(liveEpisodesAt = null).crossingSectionPairs
		assertThat(figures.episodes, name = "episodes").isEqualTo(1)
		assertThat(figures.episodesByPair, name = "pairs")
			.isEqualTo(mapOf("${crossing.firstSectionId}|${crossing.secondSectionId}" to 1))
	}

	@Test
	fun everyRouteOfANotEnforcedPairHasItsSectionsInTheView() {
		val view = buildConflictingRoutesView(load(NetworkResources.CERVENY_UJEZD_XML))
		assertThat(view.notEnforcedRows, name = "not-enforced rows").isNotEmpty()
		for (row in view.notEnforcedRows) {
			assertThat(view.routeSectionIds[row.routeA].orEmpty(), name = "sections of ${row.routeA}").isNotEmpty()
			assertThat(view.routeSectionIds[row.routeB].orEmpty(), name = "sections of ${row.routeB}").isNotEmpty()
			for (crossing in row.crossings) {
				val sections = view.routeSectionIds.getValue(row.routeA) + view.routeSectionIds.getValue(row.routeB)
				assertThat(sections.containsAll(listOf(crossing.firstSectionId, crossing.secondSectionId)), name = row.pairKey)
					.isEqualTo(true)
			}
		}
	}

	/** Review finding of #1616: every route of a not-enforced pair carries its two ends, a section at one at least. */
	@Test
	fun everyRouteOfANotEnforcedPairHasItsEndsInTheView() {
		val view = buildConflictingRoutesView(load(NetworkResources.CERVENY_UJEZD_XML))
		val routes = view.notEnforcedRows.flatMap { listOf(it.routeA, it.routeB) }.distinct()
		for (route in routes) {
			val ends = view.routeEnds[route]
			assertThat(ends, name = "ends of $route").isNotNull()
			assertThat(ends!!.beforeEntrySectionIds + ends.afterExitSectionIds, name = "neighbours of $route").isNotEmpty()
			assertThat(ends.beforeEntrySectionIds.intersect(ends.afterExitSectionIds.toSet()), name = "both ends of $route")
				.isEmpty()
		}
	}

	@Test
	fun theCountIsZeroOnVyhybnaAndBothPrahaNetworks() {
		for (
		(network, xml) in
		listOf(
			"vyhybna" to NetworkResources.VYHYBNA_XML,
			"Praha fixture" to NetworkResources.PRAHA_HLAVNI_NADRAZI_XML,
			"Praha Station" to NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML
		)
		) {
			val view = buildConflictingRoutesView(load(xml))
			val counter = conflictOverlapCounterOf(view)
			// Every route of the view granted to its own train at once, every section occupied: nothing counts.
			view.routeSectionIds.entries.forEachIndexed { index, (_, sections) ->
				sections.forEach { counter.onReserved(it, "T$index", 1.0) }
				sections.forEach { counter.onOccupied(it, 2.0) }
			}
			assertThat(counter.figures(liveEpisodesAt = 10.0), name = network).isEqualTo(ConflictOverlapFigures.NONE)
		}
	}
}
