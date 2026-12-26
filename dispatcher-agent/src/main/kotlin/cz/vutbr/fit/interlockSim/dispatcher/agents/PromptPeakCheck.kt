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

/**
 * The peak check of the prompt size without a model (Issue #1637; ruling of the traffic-simulation-expert,
 * 2026-12-08): over a list of rendered cycle messages, does the largest call still fit the context window?
 *
 * One call sends the system prompt, the tool schemas and one cycle message, and leaves room for the profile's
 * output (`num_predict`); the check measures each with [PromptBudget.tokensOf] and requires
 * `system + tools + message + num_predict < num_ctx` for the largest message. It runs in CI on hand-built worst-case
 * messages (`PromptPeakCheckTest`) and once on the messages rendered from the #1591 control run, before the R51
 * shakedown.
 */
object PromptPeakCheck {
	/**
	 * The result of one check.
	 *
	 * @property systemTokens The calibrated tokens of the system prompt.
	 * @property toolTokens The calibrated tokens of the tool schemas.
	 * @property largestMessageTokens The calibrated tokens of the largest cycle message, `0` with none.
	 * @property largestMessageIndex The index of that message, `-1` with none.
	 * @property outputReserve The output reserved for the reply (`num_predict`; `0` without a cap).
	 * @property numCtx The context window.
	 */
	data class Result(
		val systemTokens: Int,
		val toolTokens: Int,
		val largestMessageTokens: Int,
		val largestMessageIndex: Int,
		val outputReserve: Int,
		val numCtx: Long
	) {
		/** The tokens of the largest call with its output reserve. */
		val peakTokens: Long
			get() = systemTokens.toLong() + toolTokens + largestMessageTokens + outputReserve

		/** Whether the largest call fits the context window. */
		val fits: Boolean
			get() = peakTokens < numCtx
	}

	/**
	 * Checks [messages] against [numCtx] with the output reserve [numPredict] (`null`: no cap), measured with
	 * [budget]'s calibration factor.
	 */
	fun check(
		budget: PromptBudget,
		systemPrompt: String,
		toolSchemaText: String,
		messages: List<String>,
		numCtx: Long,
		numPredict: Int?
	): Result {
		val sizes = messages.map(budget::tokensOf)
		val largest = sizes.indices.maxByOrNull { sizes[it] } ?: -1
		return Result(
			systemTokens = budget.tokensOf(systemPrompt),
			toolTokens = budget.tokensOf(toolSchemaText),
			largestMessageTokens = if (largest < 0) 0 else sizes[largest],
			largestMessageIndex = largest,
			outputReserve = numPredict ?: 0,
			numCtx = numCtx
		)
	}
}
