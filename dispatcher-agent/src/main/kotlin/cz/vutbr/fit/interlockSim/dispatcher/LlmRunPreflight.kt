/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import ai.koog.prompt.llm.LLMCapability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelAvailability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelShowReply
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaConnectivityChecker
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaConnectivityResult
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import org.koin.core.scope.Scope

/** The verdict of the LLM run preflight (Issue #1626). */
sealed interface PreflightVerdict {
	/** The model is pulled and reports what the run needs: the run may start. */
	data object Passed : PreflightVerdict

	/** The run must not start; [message] is the one English line for the operator, with the next step. */
	data class Failed(
		val message: String
	) : PreflightVerdict
}

/**
 * The LLM run preflight (Issue #1626, Goal 9B SP10.6): before the first tick of an LLM run, it checks that Ollama
 * answered, that the run's model is pulled, that it reports the `tools` capability and, when the run's profile sets
 * `think`, the `thinking` capability. A failure stops the run before it starts: the CLI exits with
 * `PREFLIGHT_FAILED_EXIT_CODE`, the GUI shows the message in a dialog; no run starts and no run JSON is written.
 *
 * **One read.** It makes no `/api/show` call of its own: it waits, bounded, for the run's one run-start read
 * ([ModelProfileHolder.awaitReplyBlocking], Issue #1531). The tool decision is [OllamaConnectivityChecker.evaluate];
 * this object is the one owner of the capability check (#1633 and #1631 read its result).
 *
 * **Where it runs.** On a worker thread before the context runs: never on the event dispatch thread, never in a
 * kDisco process. Only an LLM run has a started [ModelProfileHolder]; the rule-based arms, the scripted twins, the
 * replay and `:fast-sim` start none, so [check] returns `null` for them and nothing is checked.
 *
 * @since Issue #1626 (Goal 9B SP10.6)
 */
object LlmRunPreflight {
	/** The variable that names the Ollama base URL (`OllamaExecutorConfig`). */
	const val BASE_URL_VARIABLE: String = "OLLAMA_BASE_URL"

	/**
	 * The preflight of the run in [scope]: `null` when the run is no LLM run (its [ModelProfileHolder] did not start
	 * a read), else the verdict on the run's one `/api/show` read. Blocks for at most the holder's bound.
	 *
	 * The run's profile and executor configuration are resolved only once the holder shows an LLM run: a rule-based
	 * run never resolves them, so an unshipped `-D` model (whose profile resolution throws) cannot stop it.
	 */
	fun check(scope: Scope): PreflightVerdict? {
		val holder = scope.getOrNull<ModelProfileHolder>()?.takeIf { it.isStarted } ?: return null
		return check(
			holder,
			scope.getOrNull<DispatcherModelProfile>()?.think,
			scope.getOrNull<OllamaExecutorConfig>()?.ollamaEndpoint ?: "(unknown)"
		)
	}

	/**
	 * The preflight on [holder]'s read for a run whose profile sets [think], against the Ollama at [endpoint]: `null`
	 * when [holder] is absent or started no read (no LLM run). Blocks for at most the holder's bound.
	 */
	fun check(
		holder: ModelProfileHolder?,
		think: Boolean?,
		endpoint: String
	): PreflightVerdict? {
		val reply = holder?.takeIf { it.isStarted }?.awaitReplyBlocking() ?: return null
		return evaluate(reply, think, endpoint)
	}

	/** The verdict on [reply] for a run whose profile sets [think], against the Ollama at [endpoint]. */
	fun evaluate(
		reply: ModelShowReply,
		think: Boolean?,
		endpoint: String
	): PreflightVerdict {
		val tag = reply.profile.tag
		return when (val availability = reply.availability) {
			is ModelAvailability.Unreachable -> {
				failed(
					"Ollama is not reachable at $endpoint ($BASE_URL_VARIABLE): ${availability.reason}. " +
						"Start Ollama or set $BASE_URL_VARIABLE to a running Ollama."
				)
			}

			is ModelAvailability.TimedOut -> {
				failed(
					"Ollama at $endpoint ($BASE_URL_VARIABLE) did not answer in time: ${availability.reason}. " +
						"The machine can be overloaded, or the address can be wrong. Check that Ollama runs at this " +
						"address, then start the run again."
				)
			}

			is ModelAvailability.Failed -> {
				failed(
					"Ollama at $endpoint ($BASE_URL_VARIABLE) could not describe the model '$tag': " +
						"${availability.reason}. Check this error and that $BASE_URL_VARIABLE names an Ollama, " +
						"then start the run again."
				)
			}

			ModelAvailability.NotMeasured -> {
				failed(
					"The availability of the model '$tag' was not measured; the run cannot be checked. Check that " +
						"`ollama show $tag` answers on the Ollama at $endpoint ($BASE_URL_VARIABLE), " +
						"then start the run again."
				)
			}

			ModelAvailability.NotPulled -> {
				toolVerdict(tag, endpoint, null, think)
			}

			is ModelAvailability.Shown -> {
				toolVerdict(tag, endpoint, availability.capabilities, think)
			}
		}
	}

	private fun toolVerdict(
		tag: String,
		endpoint: String,
		capabilities: Set<String>?,
		think: Boolean?
	): PreflightVerdict {
		val koogCapabilities =
			capabilities?.let { names ->
				if (ModelAvailability.TOOLS in names) listOf<LLMCapability>(LLMCapability.Tools) else emptyList()
			}
		return when (OllamaConnectivityChecker.evaluate(koogCapabilities)) {
			OllamaConnectivityResult.ModelNotPulled -> {
				failed("The model '$tag' is not pulled on the Ollama at $endpoint. Pull the model with `ollama pull $tag`.")
			}

			OllamaConnectivityResult.ModelLacksToolSupport -> {
				failed(
					"The model '$tag' does not report the '${ModelAvailability.TOOLS}' capability, so it cannot call " +
						"the dispatcher's tools. Pull a tool-capable model with `ollama pull <tag>` and select it."
				)
			}

			OllamaConnectivityResult.Available -> {
				if (think == true && ModelAvailability.THINKING !in capabilities.orEmpty()) {
					failed(
						"The model '$tag' does not report the '${ModelAvailability.THINKING}' capability, but its " +
							"profile sets think. Pull a thinking model with `ollama pull <tag>` or use a profile " +
							"without think."
					)
				} else {
					PreflightVerdict.Passed
				}
			}
		}
	}

	private fun failed(reason: String): PreflightVerdict.Failed = PreflightVerdict.Failed("LLM preflight failed: $reason")
}
