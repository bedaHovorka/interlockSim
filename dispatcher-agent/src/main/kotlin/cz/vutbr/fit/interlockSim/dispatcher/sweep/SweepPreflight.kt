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
 * LLM cell of the grid may start, else the English message of the first failure. A failure stops the campaign before
 * run 1; it is not counted as a run.
 */
fun interface SweepPreflight {
	/** `null` when the grid's runs may start; else why not, with the next step. */
	fun check(grid: SweepGrid): String?
}

/** The campaign's preflight failed (Issue #1626): no run was launched. [message] is the preflight's English line. */
class SweepPreflightFailedException(
	message: String
) : RuntimeException(message)

/**
 * The production [SweepPreflight] (Issue #1626): for each distinct model tag the grid's LLM cells resolve (the same
 * shipped-profile resolution the forked child makes from the cell's `-D` flags), one `/api/show` read through
 * [source] and the verdict of [LlmRunPreflight.evaluate]. A grid without an LLM cell checks nothing.
 *
 * @param endpoint the Ollama base URL the children use (`OllamaExecutorConfig.default().ollamaEndpoint`)
 * @param source the `/api/show` reader; the default reads [endpoint]
 */
class OllamaSweepPreflight(
	private val endpoint: String = OllamaExecutorConfig.default().ollamaEndpoint,
	private val source: ModelfileHashSource = OllamaModelfileHashSource(endpoint)
) : SweepPreflight {
	override fun check(grid: SweepGrid): String? =
		grid
			.axes
			.cells()
			.filter { it.arm == DispatcherArm.LLM_TOOL_CALLING }
			.map { cell ->
				val flags = cell.systemProperties(runId = "", runsRoot = "")
				val profile = DispatcherModelProfiles.shipped.resolve(OllamaExecutorConfig.default().modelName, flags::get)
				profile.derivedTag to profile.think
			}.distinct()
			.firstNotNullOfOrNull { (tag, think) ->
				(LlmRunPreflight.evaluate(source.show(tag), think, endpoint) as? PreflightVerdict.Failed)?.message
			}
}
