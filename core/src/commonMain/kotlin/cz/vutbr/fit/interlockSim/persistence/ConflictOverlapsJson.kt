/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.persistence

import cz.vutbr.fit.interlockSim.sim.metrics.ConflictOverlapFigures
import cz.vutbr.fit.interlockSim.sim.metrics.OverlapEpisodes
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The railway-outcome key of the R40 count (Issue #1616, schema 53 provisional). */
internal const val CONFLICT_OVERLAPS_KEY: String = "conflictOverlaps"

/**
 * The R40 count of a run as the JVM `RailwayOutcome.conflictOverlaps` writes it (Issue #1616, schema 53 provisional):
 * per kind its episodes, the longest episode in simulated seconds and the episodes per pair; [JsonNull] when the run
 * recorded none.
 */
internal fun conflictOverlapsJson(figures: ConflictOverlapFigures?): JsonElement =
	figures?.let {
		buildJsonObject {
			put("notEnforcedRoutePairs", episodesJson(it.notEnforcedRoutePairs))
			put("crossingSectionPairs", episodesJson(it.crossingSectionPairs))
		}
	} ?: JsonNull

private fun episodesJson(episodes: OverlapEpisodes): JsonObject =
	buildJsonObject {
		put("episodes", episodes.episodes.toLong())
		put("longestEpisodeSeconds", episodes.longestEpisodeSeconds)
		putJsonObject("episodesByPair") { episodes.episodesByPair.forEach { (pair, count) -> put(pair, count.toLong()) } }
	}
