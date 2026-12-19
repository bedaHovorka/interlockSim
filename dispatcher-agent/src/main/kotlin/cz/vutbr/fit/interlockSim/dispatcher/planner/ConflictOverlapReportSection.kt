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

/**
 * The R40 section of the reliability report (Issue #1616, owner ruling R40): every run whose R40 count is above 0,
 * apart, with its episodes, its longest episodes and its pairs. Such a run is no evidence of safe movement (R18; the
 * scissors gap is #1540), and the occupancy count is conservative. Runs that did not record the count (an older file,
 * a run wired without it) are counted, never shown as zero.
 */
internal fun appendConflictOverlaps(
	sb: StringBuilder,
	reports: List<ArmReport>
) {
	val snapshots = reports.flatMap { it.snapshots }
	val flagged = snapshots.filter { it.railwayOutcome.conflictOverlaps?.anyEpisode == true }
	val unrecorded = snapshots.count { it.railwayOutcome.conflictOverlaps == null }

	sb.appendLine(RunReportAggregator.CONFLICT_OVERLAPS_HEADING)
	sb.appendLine()
	sb.appendLine(
		"Runs in which both routes of a not-enforced route pair were live at once, or both track sections of a " +
			"crossing section pair were occupied at once (R40). A count above 0 is no evidence of a collision and " +
			"none of safe movement (R18, #1540)."
	)
	sb.appendLine()
	if (flagged.isEmpty()) {
		sb.appendLine("No run had an R40 episode.")
	} else {
		sb.appendLine("| Arm | RunId | Route-pair episodes | Longest (s) | Crossing-section episodes | Longest (s) | Pairs |")
		sb.appendLine("|---|---|---|---|---|---|---|")
		for (snap in flagged) {
			val overlaps = checkNotNull(snap.railwayOutcome.conflictOverlaps)
			val routes = overlaps.notEnforcedRoutePairs
			val sections = overlaps.crossingSectionPairs
			val pairs =
				(routes.episodesByPair + sections.episodesByPair).entries.joinToString("; ") { "${it.key}=${it.value}" }
			sb.appendLine(
				"| ${snap.arm} | ${snap.runId} | ${routes.episodes} | ${routes.longestEpisodeSeconds} | " +
					"${sections.episodes} | ${sections.longestEpisodeSeconds} | ${pairs.replace("|", "\\|")} |"
			)
		}
	}
	if (unrecorded > 0) {
		sb.appendLine()
		sb.appendLine("$unrecorded run(s) did not record the count (not recorded, not zero).")
	}
	sb.appendLine()
}
