/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff

/**
 * The wiring check of an LLM agent arm (Issue #1588, KTL review B3/B4 of #1674), run by the wiring layer before the
 * run starts ([KoogAgentFactory.checkWiring]). The agent itself is built lazily on the first cycle, and a failure
 * there becomes a silent cycle that repeats every cycle, so a mis-wired arm must fail here instead.
 *
 * For [ToolSurface.V2] it requires the published [v2Inputs] (the route table built at wiring and the snapshot the
 * tools pre-check on) and an [emissionPoster] that is a [RoutingHandOff]: any other poster has no command channel,
 * so every V2 command would be dropped while the tool answers "accepted". [ToolSurface.V1] needs neither.
 *
 * A plain function of what it checks, so a later check (the static parts of the prompt, #1637) adds a parameter.
 *
 * @throws IllegalStateException when the arm is mis-wired
 */
internal fun checkAgentWiring(
	surface: ToolSurface,
	v2Inputs: V2ToolInputs?,
	emissionPoster: DecisionPoster
) {
	if (surface != ToolSurface.V2) return
	checkNotNull(v2Inputs) {
		"A ${ToolSurface.V2} prompt variant needs the route table built at wiring (V2ToolInputs); none was declared"
	}
	check(emissionPoster is RoutingHandOff) {
		"A ${ToolSurface.V2} prompt variant needs a RoutingHandOff as its emission poster to carry V2 commands; " +
			"got ${emissionPoster::class.simpleName}"
	}
}
