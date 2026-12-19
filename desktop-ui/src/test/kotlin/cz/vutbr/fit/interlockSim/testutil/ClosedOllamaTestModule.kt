/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * R51 test module: the closed Ollama port of an LLM-arm test (Issue #1643 review round)
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * The closed local port: no model answers there, whatever `OLLAMA_BASE_URL` the machine sets
 * (R51: no live model in a test that builds an LLM arm).
 */
const val CLOSED_OLLAMA_ENDPOINT: String = "http://127.0.0.1:9"

/**
 * The R51 module of a test whose LLM run must never reach a model: binds the
 * [OllamaExecutorConfig] single to [CLOSED_OLLAMA_ENDPOINT]. Load it through
 * `KoinTestBase.getOverrideModule()` — a module of the startKoin list that comes after the test
 * module — and not inside the test module: an included module's duplicate binding
 * (`dispatcherAgentModule` binds the config too) wins the load order over a definition the test
 * module binds itself, and only the last list entry takes the type back.
 */
val closedOllamaEndpointModule: Module =
	module {
		single<OllamaExecutorConfig> {
			OllamaExecutorConfig(ollamaEndpoint = CLOSED_OLLAMA_ENDPOINT)
		}
	}
