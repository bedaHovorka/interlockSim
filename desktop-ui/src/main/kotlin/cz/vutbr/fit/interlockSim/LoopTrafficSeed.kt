/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP11.9 (Issue #1636): the traffic seed of the vyhybna and Červený Újezd loops.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.ExampleRegistry.LoopTraffic

/**
 * The traffic of the vyhybna and Červený Újezd loops (`shuntingLoop`, `shuntingLoopAI`, `cervenyUjezd`,
 * `cervenyUjezdAI`, console and GUI; Issue #1636, ruling of the traffic-simulation-expert): the loop's own defaults
 * with the generator seed `args[3]`, default 0, the historical seed. Without the argument the traffic is
 * [LoopTraffic.DEFAULT], so the #895 bracket and the control-arm goldens are unchanged. It reads nothing else, so the
 * rule-based and the LLM arm get the same arrivals for the same seed (paired runs, as [ExampleRegistry.prahaTraffic]),
 * and a seed that is not a number fails the build as it does for Praha. The `*Sync` twins and `fast-sim` take no seed.
 */
internal fun loopTrafficOf(args: Array<String>): LoopTraffic =
	LoopTraffic.DEFAULT.copy(seed = args.getOrNull(SEED_ARG_INDEX)?.toLong() ?: LoopTraffic.DEFAULT.seed)

/** The index of the optional traffic seed among the `example` arguments (`example <name> <endTime> <seed>`). */
private const val SEED_ARG_INDEX = 3
