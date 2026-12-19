/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * Issue #1616 (owner ruling R40): a run with an R40 count above 0 is reported apart, in a section of its own; it is
 * no evidence of safe movement (R18).
 */
class ConflictOverlapReportSectionTest {
	private val aggregator = RunReportAggregator(mockk(relaxed = true))

	private fun outcome(routeEpisodes: Long): RailwayOutcome =
		RailwayOutcome(
			conflictOverlaps =
				ConflictOverlapsOutcome(
					notEnforcedRoutePairs =
						OverlapEpisodesOutcome(
							routeEpisodes,
							if (routeEpisodes > 0L) 1.5 else 0.0,
							if (routeEpisodes > 0L) mapOf("A→B[]|C→D[]" to routeEpisodes) else emptyMap()
						),
					crossingSectionPairs = OverlapEpisodesOutcome(0L, 0.0, emptyMap())
				)
		)

	private fun section(vararg snapshots: DispatcherRunSnapshot): String {
		val md = aggregator.renderMarkdown(aggregator.aggregateByArm(snapshots.toList()))
		return md.substringAfter(RunReportAggregator.CONFLICT_OVERLAPS_HEADING).substringBefore("\n## ")
	}

	@Test
	fun `a run with an R40 episode is listed apart with its pairs`() {
		val text =
			section(
				runSnapshot(runId = "overlapping", railwayOutcome = outcome(2L)),
				runSnapshot(runId = "quiet", railwayOutcome = outcome(0L))
			)

		assertThat(text).contains("| RULE_BASED | overlapping | 2 | 1.5 | 0 | 0.0 | A→B[]\\|C→D[]=2 |")
		assertThat(text).doesNotContain("quiet")
	}

	@Test
	fun `runs without an episode and runs without the count are said so and not shown as zero rows`() {
		val text =
			section(
				runSnapshot(runId = "quiet", railwayOutcome = outcome(0L)),
				runSnapshot(runId = "older", railwayOutcome = RailwayOutcome.UNMEASURED)
			)

		assertThat(text).contains("No run had an R40 episode")
		assertThat(text).contains("1 run(s) did not record the count")
	}
}
