/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptBudget
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface

/**
 * The prompt reserve of the acceptance test (Issue #1737, arbiter ruling of 2026-12-20): Orders 11 and 12 add the
 * waiting-trains block of #1745 (at most 400 tokens) and the cost block of #1749 (at most 1,000 tokens) to the V2 cycle
 * message after this run, so each accepted profile leaves [REQUIRED_TOKENS] tokens free: `num_ctx` minus the output
 * reserve (`num_predict`) minus the sum of the V2 part budgets ([PromptBudget.totalOf]). It is computed from the
 * budgets, with no model; the acceptance test is V2-only, so the V2 surface is the one measured.
 *
 * The carve of the V2 budgets that the measured static parts do not use (procedure 640 of 800, tool schemas 595 of 800,
 * STATION TOPOLOGY on Praha 1,630 of 2,000, as `PromptStaticPartsBudgetTest` prints them) frees at most 735 tokens, so
 * it cannot give ThinkingCap the 1,508 it lacks; its cell runs at [numCtxFor] as a recorded override instead.
 */
object PromptReserve {
	/** The tokens each accepted profile leaves free: 400 (waiting trains) + 1,000 (cost block) + 200 margin. */
	const val REQUIRED_TOKENS: Long = 1_600L

	/** `num_ctx` values are whole multiples of this (16,384, 20,480, 32,768). */
	const val NUM_CTX_STEP: Long = 4_096L

	/** The free room of [profile] on the V2 surface: `num_ctx` - `num_predict` - the sum of the V2 part budgets. */
	fun freeRoom(profile: DispatcherModelProfile): Long =
		profile.numCtx - (profile.expectedNumPredict ?: 0) - PromptBudget.totalOf(ToolSurface.V2)

	/** The smallest `num_ctx` that leaves the reserve: the profile's own when it already does, else rounded up. */
	fun numCtxFor(profile: DispatcherModelProfile): Long {
		if (freeRoom(profile) >= REQUIRED_TOKENS) return profile.numCtx
		val needed = PromptBudget.totalOf(ToolSurface.V2) + (profile.expectedNumPredict ?: 0) + REQUIRED_TOKENS
		return (needed + NUM_CTX_STEP - 1) / NUM_CTX_STEP * NUM_CTX_STEP
	}
}
