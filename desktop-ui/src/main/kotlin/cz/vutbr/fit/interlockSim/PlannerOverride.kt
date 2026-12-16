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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter

/**
 * The planner a caller of `ExampleRegistry.wireDispatcherAgent` supplies instead of the Koin binding (SP2b.9, Issue
 * #566), with what decides its command path.
 *
 * [tickSource] (SP2c.20 follow-up, #843) is the un-wrapped [KoogAgentPlanAdapter] behind [planner] (when [planner] is a
 * `MeasuringPlanAdapter` wrapping one), so `AgentLoopDriver` attributes each cycle via `addTickListener`; an arm with
 * a tick source goes over the routed path. [routedAuthor] (Issue #1641) is the author of a planner without a tick
 * source that goes over the routed path (the scripted twin of the LLM arm, `ScriptedLlmSource`); `null` keeps such a
 * planner on the inline path of the rule-based arms.
 */
internal class PlannerOverride(
	val planner: DispatcherPlanner,
	val tickSource: KoogAgentPlanAdapter? = null,
	val routedAuthor: ActionAuthor? = null
)
