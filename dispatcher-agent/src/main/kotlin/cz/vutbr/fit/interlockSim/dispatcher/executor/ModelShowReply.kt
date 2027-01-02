/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.executor

/**
 * What the run-start `/api/show` read (Issue #1531) learned about the model besides its profile (Issue #1626): whether
 * Ollama answered, whether the model is pulled, and which capabilities it reports. The LLM run preflight decides on
 * it; the run JSON never carries it (only [ModelShowReply.profile] is recorded), so it adds no run-JSON key.
 *
 * @since Issue #1626 (Goal 9B SP10.6)
 */
sealed interface ModelAvailability {
	/** Ollama answered with the model's details; [capabilities] are the names it reports (`tools`, `thinking`, ...). */
	data class Shown(
		val capabilities: Set<String>
	) : ModelAvailability

	/** Ollama answered that it does not know the model (HTTP 404): the model is not pulled. */
	data object NotPulled : ModelAvailability

	/** No HTTP reply came: the connection failed. [reason] is English. */
	data class Unreachable(
		val reason: String
	) : ModelAvailability

	/**
	 * The read ran past its bound (Issue #1995): an overloaded machine or a wrong address; nothing says that Ollama
	 * is down. [reason] is English.
	 */
	data class TimedOut(
		val reason: String
	) : ModelAvailability

	/** Ollama answered, but with an error status or a reply that could not be read. [reason] is English. */
	data class Failed(
		val reason: String
	) : ModelAvailability

	/** The source does not read availability (a test source that only returns a profile). */
	data object NotMeasured : ModelAvailability

	companion object {
		/** The capability name Ollama reports for a model that can call tools. */
		const val TOOLS: String = "tools"

		/** The capability name Ollama reports for a model that can think. */
		const val THINKING: String = "thinking"
	}
}

/**
 * The result of the one run-start `/api/show` read (Issue #1626): the model [profile] the run JSON records (Issue
 * #1342) and the [availability] the LLM run preflight checks.
 */
data class ModelShowReply(
	val profile: ModelProfileRecord,
	val availability: ModelAvailability
)
