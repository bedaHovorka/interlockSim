/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.dispatcher.CycleLatencyWindow
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherPacing
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.publish
import org.koin.core.scope.Scope

/**
 * Wires the R10 pacing of one LLM run (Issue #1618): the rolling p95 window of [planner]'s model-call cycles (fed by
 * its tick listener on the dispatcher thread; the profile's expected p95 fills the empty slots and its inference
 * timeout counts a deadline miss), and the [DispatcherPacing] that reads it with the profile's minimum speed.
 *
 * The pacing is published in [scope] (the GUI runner wraps itself in a pacing controller when it finds one) and is the
 * run recorder's pacing source, so the run JSON carries its figures. Only the LLM arm calls this: the rule-based arms,
 * the scripted twins, the replay and `:fast-sim` keep their own throttle.
 *
 * Its own file: `ExampleRegistry` is near the detekt `LargeClass` limit. Call it after the LLM recorder is declared.
 */
internal fun wireLlmPacing(
	scope: Scope,
	planner: KoogAgentPlanAdapter
): DispatcherPacing {
	val profile = scope.get<DispatcherModelProfile>()
	val window =
		CycleLatencyWindow(
			expectedP95Seconds = profile.expectedP95CycleLatencySeconds,
			deadlineSeconds = profile.inferenceTimeoutSeconds.toDouble()
		)
	planner.addTickListener(window)
	val pacing = DispatcherPacing(window::p95Seconds, profile.minimumPacedSpeed)
	scope.publish(pacing)
	scope.getOrNull<DispatcherRunRecorder>()?.recordPacing(pacing::figures)
	return pacing
}
