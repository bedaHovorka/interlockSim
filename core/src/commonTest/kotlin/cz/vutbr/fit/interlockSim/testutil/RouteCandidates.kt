/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Test utility: PathCandidates built from real routes (commonTest twin of the jvmTest PathCandidates.kt)
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.context.navigation.PathCandidate
import cz.vutbr.fit.interlockSim.context.navigation.TopologyNavigator
import cz.vutbr.fit.interlockSim.objects.cells.CellUtilities
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection

/**
 * The [PathCandidate] of one route: [sections] as given, `switchMovementCount` counted by walking them
 * from [start] with `getSecondEnd` and counting every separator that is a [RailSwitch] (dynamic
 * wrappers unwrapped), [start] included; `conflictRiskWeight` `0.0`.
 *
 * The switch count of the navigator's former `findCandidatePaths`, removed in Issue #1466 (no
 * production caller, and its switch-blind listing was unbounded). The candidate pipeline
 * (`CandidatePathRuleEngine`; the SP2b.3 path-command translator was deleted in Issue #1480) is dormant (Issue #978), so only its tests build
 * candidates, here.
 */
fun pathCandidateOf(
	start: PathSeparator,
	sections: List<TrackSection>
): PathCandidate {
	var count = if (CellUtilities.assertNodeCell(start) is RailSwitch) 1 else 0
	var current: PathSeparator = start
	for (section in sections) {
		current = section.getSecondEnd(current)
		if (CellUtilities.assertNodeCell(current) is RailSwitch) count++
	}
	return PathCandidate(sections = sections, switchMovementCount = count)
}

/** The candidates of every switch-legal route from [start] to [target], over the bounded search. */
fun TopologyNavigator.switchConstrainedCandidates(
	start: PathSeparator,
	target: PathSeparator
): List<PathCandidate> = findAllSwitchConstrainedPaths(start, target).map { pathCandidateOf(start, it) }
