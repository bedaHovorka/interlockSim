/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.8 (Issue #1640): the build time of the capacity per through route on Praha.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Tag
import org.koin.core.component.get
import kotlin.test.Test

/**
 * [throughRouteCapacityOf] on the Praha Station variant, the network of the Praha examples, which build it at wiring
 * for every arm (Issue #1640; traffic-simulation-expert ruling, fork A). Each round builds on a fresh context, so the
 * navigator's route cache starts cold, as it does at wiring. The time is printed for the PR.
 *
 * **Tripwire, not a benchmark:** a build must stay at or below [BUILD_TRIPWIRE_MILLIS], the tripwire of
 * `PrahaRouteTableBuildBudgetTest`.
 */
@Tag("integration-test")
class PrahaThroughRouteCapacityBuildBudgetTest : CommonKoinTestBase() {
	private companion object {
		const val BUILD_TRIPWIRE_MILLIS: Long = 2_000L
		const val ROUNDS: Int = 3
		const val NANOS_PER_MILLI: Double = 1_000_000.0
		const val ORDERED_PAIRS: Int = 110
		const val LEGAL_PAIRS: Int = 30
	}

	@Test
	fun thePrahaCapacityBuildsWithinTheTripwire() {
		repeat(ROUNDS) { round ->
			val ctx =
				CommonTestFixtures
					.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get())
					.tracked()
			ctx.getInOuts()
			val start = System.nanoTime()
			val capacity = throughRouteCapacityOf(ctx, trainLengthMetres = 40.0, noPlatformStationTracks = setOf("k9"))
			val millis = (System.nanoTime() - start) / NANOS_PER_MILLI
			// stdout, not the logger: test logging is WARN-only, and the numbers belong in the JUnit XML.
			println(
				"Praha Station variant capacity per through route (#1640) round $round: build " +
					"${"%.1f".format(java.util.Locale.ROOT, millis)} ms"
			)
			assertThat(millis, name = "round $round build millis (tripwire)")
				.isLessThanOrEqualTo(BUILD_TRIPWIRE_MILLIS.toDouble())
			assertThat(capacity.pairs.size, name = "ordered InOut pairs").isEqualTo(ORDERED_PAIRS)
			assertThat(capacity.pairs.values.count { it.reachableStationTracks.isNotEmpty() }, name = "legal pairs")
				.isEqualTo(LEGAL_PAIRS)
		}
	}
}
