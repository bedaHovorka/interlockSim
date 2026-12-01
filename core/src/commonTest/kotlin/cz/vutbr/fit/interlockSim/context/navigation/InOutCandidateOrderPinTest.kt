/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.7 (#1462): pin of the InOut-to-InOut candidate order before and after the RouteFinder fold.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RouteFinder
import cz.vutbr.fit.interlockSim.objects.cells.CellUtilities
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.paths.Route
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Pins the InOut-to-InOut candidate order of [DefaultPathReservationService] (Issue #1462, SP3.7).
 *
 * For an InOut-to-InOut request, `DefaultPathReservationService.findCandidatePaths` returns
 * `routeFinder.findRoutes(from, to, environment).map { it.segments }` unchanged, with the default
 * cost function ([cz.vutbr.fit.interlockSim.pathfinding.PathCostFunctions.BY_ELEMENT_COUNT]) and the
 * default cap ([RouteFinder.DEFAULT_MAX_ROUTES]). The service gets the scoped [RouteFinder] of its
 * simulation context, the same instance `getRouteFinder()` returns, so listing that finder for every
 * ordered InOut pair lists the candidates the service tries, in the order it tries them ("cheapest
 * cost first", ties in the bounded search's order).
 *
 * The values were recorded on the code before the fold of `DefaultRouteFinder` into
 * [TopologyNavigator.findAllSwitchConstrainedPaths] (base f50ee982, the #1466 head before the
 * fold; its pre-rebase twin 91d1c5fe is reflog-only) and must stay equal after it: a
 * change here also shows in the #895 bracket. A route is written as its cost and the names of the
 * nodes it passes, `from` and `to` included. Praha (station variant) has 30 pairs with routes and up
 * to 16 routes per pair, so each of its pairs is pinned by route count, the ordered costs (whole numbers:
 * an element-count cost counts sections; the digest holds the exact text) and an
 * FNV-1a 64 digest of the ordered route texts; the failure message prints the full listing.
 */
class InOutCandidateOrderPinTest : CommonKoinTestBase() {
	private companion object {
		/** vyhybna.xml: both pairs, two routes each (the two loop tracks). */
		val VYHYBNA: Map<String, List<String>> =
			mapOf(
				"A->B" to
					listOf(
						"7.0 A>zA>vA>doA1>doB1>vB>zB>B",
						"7.0 A>zA>vA>doA2>doB2>vB>zB>B"
					),
				"B->A" to
					listOf(
						"7.0 B>zB>vB>doB1>doA1>vA>zA>A",
						"7.0 B>zB>vB>doB2>doA2>vA>zA>A"
					)
			)

		/** Červený Újezd: the 8 cross-side pairs; the 4 same-side pairs have no route. */
		val CERVENY_UJEZD: Map<String, List<String>> =
			mapOf(
				"east_exit_2->west_entry_1" to
					listOf(
						"11.0 east_exit_2>homeE2>vE2>vE4>vE6>e32>w32>vW6>vW4>vW1>homeW1>west_entry_1",
						"11.0 east_exit_2>homeE2>vE2>vE4>vE6>e33>w33>vW6>vW4>vW1>homeW1>west_entry_1",
						"11.0 east_exit_2>homeE2>vE2>vE3>vE5>e31>w31>vW5>vW3>vW1>homeW1>west_entry_1",
						"11.0 east_exit_2>homeE2>vE2>vE3>vE5>e30>w30>vW5>vW3>vW1>homeW1>west_entry_1"
					),
				"east_exit_2->west_entry_2" to
					listOf(
						"11.0 east_exit_2>homeE2>vE2>vE4>vE6>e32>w32>vW6>vW4>vW2>homeW2>west_entry_2",
						"11.0 east_exit_2>homeE2>vE2>vE4>vE6>e33>w33>vW6>vW4>vW2>homeW2>west_entry_2",
						"11.0 east_exit_2>homeE2>vE2>vE3>vE5>e31>w31>vW5>vW3>vW2>homeW2>west_entry_2",
						"11.0 east_exit_2>homeE2>vE2>vE3>vE5>e30>w30>vW5>vW3>vW2>homeW2>west_entry_2"
					),
				"west_entry_1->east_exit_2" to
					listOf(
						"11.0 west_entry_1>homeW1>vW1>vW3>vW5>w31>e31>vE5>vE3>vE2>homeE2>east_exit_2",
						"11.0 west_entry_1>homeW1>vW1>vW3>vW5>w30>e30>vE5>vE3>vE2>homeE2>east_exit_2",
						"11.0 west_entry_1>homeW1>vW1>vW4>vW6>w32>e32>vE6>vE4>vE2>homeE2>east_exit_2",
						"11.0 west_entry_1>homeW1>vW1>vW4>vW6>w33>e33>vE6>vE4>vE2>homeE2>east_exit_2"
					),
				"west_entry_1->east_exit_1" to
					listOf(
						"11.0 west_entry_1>homeW1>vW1>vW3>vW5>w31>e31>vE5>vE3>vE1>homeE1>east_exit_1",
						"11.0 west_entry_1>homeW1>vW1>vW3>vW5>w30>e30>vE5>vE3>vE1>homeE1>east_exit_1",
						"11.0 west_entry_1>homeW1>vW1>vW4>vW6>w32>e32>vE6>vE4>vE1>homeE1>east_exit_1",
						"11.0 west_entry_1>homeW1>vW1>vW4>vW6>w33>e33>vE6>vE4>vE1>homeE1>east_exit_1"
					),
				"west_entry_2->east_exit_2" to
					listOf(
						"11.0 west_entry_2>homeW2>vW2>vW4>vW6>w32>e32>vE6>vE4>vE2>homeE2>east_exit_2",
						"11.0 west_entry_2>homeW2>vW2>vW4>vW6>w33>e33>vE6>vE4>vE2>homeE2>east_exit_2",
						"11.0 west_entry_2>homeW2>vW2>vW3>vW5>w31>e31>vE5>vE3>vE2>homeE2>east_exit_2",
						"11.0 west_entry_2>homeW2>vW2>vW3>vW5>w30>e30>vE5>vE3>vE2>homeE2>east_exit_2"
					),
				"west_entry_2->east_exit_1" to
					listOf(
						"11.0 west_entry_2>homeW2>vW2>vW4>vW6>w32>e32>vE6>vE4>vE1>homeE1>east_exit_1",
						"11.0 west_entry_2>homeW2>vW2>vW4>vW6>w33>e33>vE6>vE4>vE1>homeE1>east_exit_1",
						"11.0 west_entry_2>homeW2>vW2>vW3>vW5>w31>e31>vE5>vE3>vE1>homeE1>east_exit_1",
						"11.0 west_entry_2>homeW2>vW2>vW3>vW5>w30>e30>vE5>vE3>vE1>homeE1>east_exit_1"
					),
				"east_exit_1->west_entry_1" to
					listOf(
						"11.0 east_exit_1>homeE1>vE1>vE3>vE5>e31>w31>vW5>vW3>vW1>homeW1>west_entry_1",
						"11.0 east_exit_1>homeE1>vE1>vE3>vE5>e30>w30>vW5>vW3>vW1>homeW1>west_entry_1",
						"11.0 east_exit_1>homeE1>vE1>vE4>vE6>e32>w32>vW6>vW4>vW1>homeW1>west_entry_1",
						"11.0 east_exit_1>homeE1>vE1>vE4>vE6>e33>w33>vW6>vW4>vW1>homeW1>west_entry_1"
					),
				"east_exit_1->west_entry_2" to
					listOf(
						"11.0 east_exit_1>homeE1>vE1>vE3>vE5>e31>w31>vW5>vW3>vW2>homeW2>west_entry_2",
						"11.0 east_exit_1>homeE1>vE1>vE3>vE5>e30>w30>vW5>vW3>vW2>homeW2>west_entry_2",
						"11.0 east_exit_1>homeE1>vE1>vE4>vE6>e32>w32>vW6>vW4>vW2>homeW2>west_entry_2",
						"11.0 east_exit_1>homeE1>vE1>vE4>vE6>e33>w33>vW6>vW4>vW2>homeW2>west_entry_2"
					)
			)

		/** Praha station variant: pair to "count [ordered costs] digest"; the other 80 pairs have no route. */
		val PRAHA: Map<String, String> =
			mapOf(
				"N-Lib-1->S-Vin-1" to "10 [11,11,12,12,13,13,13,14,14,15] 00d06ea62ce425b4",
				"N-Lib-1->S-Vin-2" to "5 [13,13,14,14,15] ff52ad6a86a52c57",
				"N-Lib-2->S-Vin-1" to "5 [13,14,14,15,15] 8475e9670e77d610",
				"N-Lib-2->S-Vin-2" to "10 [11,12,12,13,13,13,14,14,15,15] b13dcd9d22ecbe16",
				"N-Lib-2->S-Vrs-3" to "2 [15,16] 21e0f0713bb35135",
				"N-Lib-2->S-Vrs-2" to "2 [14,15] a291505e68a21361",
				"N-Lib-2->S-Vrs-1" to "4 [12,13,14,15] 2790275f1398708b",
				"N-Vys-1->S-Vrs-3" to "13 [12,13,13,14,15,15,15,16,16,16,17,17,18] 3538b90efffdc46c",
				"N-Vys-1->S-Vrs-2" to "8 [14,14,15,15,15,16,16,17] 29d6cd382c93c5cd",
				"N-Vys-1->S-Vrs-1" to "11 [12,13,14,14,14,15,15,15,16,16,17] fb6ef494d8d95a26",
				"N-Vys-2->S-Vrs-3" to "16 [13,14,15,15,16,16,16,16,16,17,18,18,19,19,19,19] 073fad5b1a68a045",
				"N-Vys-2->S-Vrs-2" to "8 [15,16,17,17,18,18,18,18] fe02766e5479491b",
				"N-Vys-2->S-Vrs-1" to "8 [15,16,17,17,18,18,18,18] 327ac389b7e73437",
				"N-Vys-2->S-Bypass" to "5 [11,13,13,13,13] 0b45a442158f4e38",
				"N-Bypass->S-Bypass" to "1 [9] b8839301505b5812",
				"S-Vin-1->N-Lib-1" to "10 [11,11,12,12,13,13,13,14,14,15] aae072bc8db71b12",
				"S-Vin-1->N-Lib-2" to "5 [13,14,14,15,15] e458590cddc7b578",
				"S-Vin-2->N-Lib-1" to "5 [13,13,14,14,15] 6ed8b3805ee5c563",
				"S-Vin-2->N-Lib-2" to "10 [11,12,12,13,13,13,14,14,15,15] adf3e9432c3cc39e",
				"S-Vrs-3->N-Lib-2" to "2 [15,16] b2a60616aeaef527",
				"S-Vrs-3->N-Vys-1" to "13 [12,13,13,14,15,15,15,16,16,16,17,17,18] 907148ec1cf05ef4",
				"S-Vrs-3->N-Vys-2" to "16 [13,14,15,15,16,16,16,16,16,17,18,18,19,19,19,19] 1acc55104075b76d",
				"S-Vrs-2->N-Lib-2" to "2 [14,15] da7b78fde86677a5",
				"S-Vrs-2->N-Vys-1" to "8 [14,14,15,15,15,16,16,17] 38e92b2983ee4269",
				"S-Vrs-2->N-Vys-2" to "8 [15,16,17,17,18,18,18,18] f38c25b065cd8df7",
				"S-Vrs-1->N-Lib-2" to "4 [12,13,14,15] ccae4e4ca20735f5",
				"S-Vrs-1->N-Vys-1" to "11 [12,13,14,14,14,15,15,15,16,16,17] b88dcf3b29ee191a",
				"S-Vrs-1->N-Vys-2" to "8 [15,16,17,17,18,18,18,18] 556751016628f63b",
				"S-Bypass->N-Vys-2" to "5 [11,13,13,13,13] a9277156a33900b8",
				"S-Bypass->N-Bypass" to "1 [9] 65a882d05a8b68ce"
			)

		const val VYHYBNA_PAIRS: Int = 2
		const val CERVENY_UJEZD_PAIRS: Int = 12
		const val PRAHA_PAIRS: Int = 110
	}

	private fun load(xml: String): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(xml, get()).tracked()

	private fun Route.describe(): String {
		var separator: PathSeparator = start
		val names = mutableListOf(CellUtilities.assertNodeCell(separator).getName())
		for (section in segments) {
			separator = section.getSecondEnd(separator)
			names += CellUtilities.assertNodeCell(separator).getName()
		}
		return "$cost ${names.joinToString(">")}"
	}

	/** Every ordered pair of distinct InOuts of [xml] to its described routes, as the service's finder lists them. */
	private fun listing(xml: String): Map<String, List<String>> {
		val ctx = load(xml)
		val finder = ctx.getRouteFinder()
		assertThat(ctx.scope.get<RouteFinder>(), name = "finder the service is built with").isSameInstanceAs(finder)
		val inOuts = ctx.getInOuts().map { it.staticRef }
		return inOuts
			.flatMap { from ->
				inOuts.filter { it !== from }.map { to ->
					"${from.getName()}->${to.getName()}" to finder.findRoutes(from, to, ctx).map { it.describe() }
				}
			}.toMap()
	}

	private fun fnv1a64(text: String): String {
		var hash = FNV_OFFSET
		for (byte in text.encodeToByteArray()) {
			hash = (hash xor (byte.toULong() and BYTE_MASK)) * FNV_PRIME
		}
		return hash.toString(HEX_RADIX).padStart(DIGEST_LENGTH, '0')
	}

	/** The element-count cost of a described route ("11.0 A>B" gives "11"); rejects fractions. */
	private fun wholeElementCountCost(route: String): String {
		val cost = route.substringBefore(' ').toDouble()
		require(cost.rem(1.0) == 0.0) { "expected a whole element-count cost, got $cost" }
		return cost.toInt().toString()
	}

	private fun summary(routes: List<String>): String {
		val costs = routes.joinToString(",") { wholeElementCountCost(it) }
		return "${routes.size} [$costs] ${fnv1a64(routes.joinToString(" | "))}"
	}

	@Test
	fun vyhybnaInOutCandidateOrderIsPinned() {
		val listing = listing(NetworkResources.VYHYBNA_XML)

		assertThat(listing.size, name = "ordered InOut pairs").isEqualTo(VYHYBNA_PAIRS)
		assertThat(listing.filterValues { it.isNotEmpty() }, name = "vyhybna candidates").isEqualTo(VYHYBNA)
	}

	@Test
	fun cervenyUjezdInOutCandidateOrderIsPinned() {
		val listing = listing(NetworkResources.CERVENY_UJEZD_XML)

		assertThat(listing.size, name = "ordered InOut pairs").isEqualTo(CERVENY_UJEZD_PAIRS)
		assertThat(listing.filterValues { it.isNotEmpty() }, name = "Červený Újezd candidates")
			.isEqualTo(CERVENY_UJEZD)
	}

	@Test
	fun prahaInOutCandidateOrderIsPinned() {
		val listing = listing(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML)
		val withRoutes = listing.filterValues { it.isNotEmpty() }
		val full = withRoutes.entries.joinToString("\n") { (pair, routes) -> "$pair: ${routes.joinToString(" | ")}" }

		assertThat(listing.size, name = "ordered InOut pairs").isEqualTo(PRAHA_PAIRS)
		assertThat(withRoutes.mapValues { summary(it.value) }, name = "Praha candidates; full listing:\n$full")
			.isEqualTo(PRAHA)
	}
}

private val FNV_OFFSET: ULong = 0xcbf29ce484222325UL
private val FNV_PRIME: ULong = 0x100000001b3UL
private val BYTE_MASK: ULong = 0xffUL
private const val HEX_RADIX: Int = 16
private const val DIGEST_LENGTH: Int = 16
