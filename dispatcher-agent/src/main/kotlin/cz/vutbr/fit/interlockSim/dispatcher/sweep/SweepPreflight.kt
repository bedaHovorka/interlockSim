/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.sweep

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.LlmRunPreflight
import cz.vutbr.fit.interlockSim.dispatcher.PreflightVerdict
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm

/**
 * The `aiSweep` campaign's preflight (Issue #1626): run once before the first child, it returns `null` when every
 * pending LLM cell may start, else the English message of the first failure. A failure stops the campaign before
 * run 1; it is not counted as a run. The driver asks it only about the LLM cells that still have a pending run, so a
 * resumed sweep whose LLM runs are all present is never stopped by it.
 */
fun interface SweepPreflight {
	/** `null` when the runs of [cells] (the distinct pending LLM cells) may start; else why not, with the next step. */
	fun check(cells: List<SweepCell>): String?
}

/** The campaign's preflight failed (Issue #1626): no run was launched. [message] is the preflight's English line. */
class SweepPreflightFailedException(
	message: String
) : RuntimeException(message)

/**
 * The production [SweepPreflight] (Issue #1626): for each distinct model tag and `think` the LLM cells resolve (the
 * same shipped-profile resolution the forked child makes from the cell's `-D` flags), one `/api/show` read through
 * [source] and the verdict of [LlmRunPreflight.evaluate]. No LLM cell, no check. A cell whose model has no shipped
 * profile fails the preflight with a message that names the cell, before any read.
 *
 * @param endpoint the Ollama base URL the children use ([OllamaExecutorConfig.endpoint]; reads no model profile, so
 *   building this preflight for a rule-only or `--dry-run` grid loads none, Issue #1633)
 * @param source the `/api/show` reader; the default reads [endpoint]
 */
class OllamaSweepPreflight(
	private val endpoint: String = OllamaExecutorConfig.endpoint(),
	private val source: ModelfileHashSource = OllamaModelfileHashSource(endpoint)
) : SweepPreflight {
	override fun check(cells: List<SweepCell>): String? {
		val models = mutableListOf<Pair<String, Boolean?>>()
		for (cell in cells.filter { it.arm == DispatcherArm.LLM_TOOL_CALLING }) {
			val flags = cell.systemProperties(runId = "", runsRoot = "")
			val profile =
				try {
					DispatcherModelProfiles.shipped.resolve(OllamaExecutorConfig.default().modelName, flags::get)
				} catch (e: IllegalStateException) {
					// A model with no shipped profile: the child would stop at once, so the campaign stops before run 1.
					return "LLM preflight failed: the sweep cell of example '${cell.example}' with model " +
						"'${cell.model}' has no runnable model profile: ${e.message}"
				}
			models += profile.derivedTag to profile.think
		}
		return models.distinct().firstNotNullOfOrNull { (tag, think) ->
			(LlmRunPreflight.evaluate(source.show(tag), think, endpoint) as? PreflightVerdict.Failed)?.message
		}
	}
}
