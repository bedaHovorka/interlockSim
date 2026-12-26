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

/**
 * The episodes of one kind of the R40 count (Issue #1616, owner ruling R40).
 *
 * @property episodes the episodes of the run: an episode starts at the event that makes the condition true and ends
 *   at the event that makes it false
 * @property longestEpisodeSeconds the longest episode in simulated seconds; an episode still open at the run end
 *   counts up to it
 * @property episodesByPair the episodes per pair that had one, by pair key in key order
 */
data class OverlapEpisodes(
	val episodes: Int,
	val longestEpisodeSeconds: Double,
	val episodesByPair: Map<String, Int>
) {
	companion object {
		/** No episode. */
		val NONE: OverlapEpisodes = OverlapEpisodes(0, 0.0, emptyMap())
	}
}

/**
 * The R40 count of a run (Issue #1616, owner ruling R40; scissors request 2 of the railway-civil-engineer):
 *
 * - [notEnforcedRoutePairs]: the episodes in which both routes of a not-enforced pair of the conflicting-routes table
 *   (`ConflictingRoutesView.notEnforcedRows`) were live at once, by pair key `routeA|routeB`;
 * - [crossingSectionPairs]: the episodes in which both track sections of a crossing section pair were occupied at once,
 *   by `firstSectionId|secondSectionId`.
 *
 * A count above 0 is no evidence of a collision and no evidence of safe movement (R18; the scissors gap is #1540):
 * the occupancy count is conservative, a diagonal section is longer than its diamond.
 */
data class ConflictOverlapFigures(
	val notEnforcedRoutePairs: OverlapEpisodes,
	val crossingSectionPairs: OverlapEpisodes
) {
	/** Whether either kind had an episode: such a run is reported apart. */
	val anyEpisode: Boolean get() = notEnforcedRoutePairs.episodes > 0 || crossingSectionPairs.episodes > 0

	companion object {
		/** The figures of a run with no episode, or of a network with no such pair. */
		val NONE: ConflictOverlapFigures = ConflictOverlapFigures(OverlapEpisodes.NONE, OverlapEpisodes.NONE)
	}
}

/**
 * The source of a run's R40 count (Issue #1616), recorded once at wiring through
 * [MetricsCollectionService.recordConflictOverlaps] and read at the run end.
 */
fun interface ConflictOverlapSource {
	/** The figures so far; an episode still open is measured up to [liveEpisodesAt] (`null`: up to its start). */
	fun figures(liveEpisodesAt: Double?): ConflictOverlapFigures
}
