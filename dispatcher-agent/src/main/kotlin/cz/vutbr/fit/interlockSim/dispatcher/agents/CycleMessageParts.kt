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

import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs

/**
 * The parts of the cycle message an agent renders, handed to [AgentService.createDispatchAgent] as one value
 * (Issue #1639, #1249).
 *
 * @property promptBudget The tool surface the cycle message names (Issue #1588) and the budgets its dynamic parts are
 *   cut to, calibrated with the model profile's factor (Issue #1637).
 * @property yourRoutes The V2 YOUR ROUTES block (Issue #1249): the profile's warning lead time and the orphan
 *   sweeper's deadline source. The default flags nothing and reads only the kernel deadline.
 * @property v2Inputs The route table and snapshot the V2 tools pre-check against; on [ToolSurface.V2] the cycle
 *   message reads them to name the `via` of an ambiguous NEXT SECTION (ruling D2 on #1639). `null` (the default, and
 *   always on V1) offers every NEXT SECTION without a `via`.
 * @property asksForRealToolCalls Whether the cycle message is the one of [PromptVariant.V2_REAL_CALLS].
 */
class CycleMessageParts(
	val promptBudget: PromptBudget = PromptBudget(ToolSurface.DEFAULT),
	val yourRoutes: YourRoutesBlock = YourRoutesBlock(),
	val v2Inputs: V2ToolInputs? = null,
	val asksForRealToolCalls: Boolean = false
)
