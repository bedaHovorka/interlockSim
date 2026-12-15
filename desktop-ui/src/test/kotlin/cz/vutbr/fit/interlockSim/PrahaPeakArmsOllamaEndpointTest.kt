/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * R51 tripwire: PrahaPeakArmsRunTest resolves the closed Ollama port (Issue #1643 review round)
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.testutil.CLOSED_OLLAMA_ENDPOINT
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.closedOllamaEndpointModule
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get

/**
 * The R51 tripwire of [PrahaPeakArmsRunTest] (the #1643 review round): whatever the machine's
 * `OLLAMA_BASE_URL` is and whether a live Ollama answers on it, this test's Koin setup must resolve
 * the [OllamaExecutorConfig] endpoint of the closed local port, so an LLM example run of the class
 * never reaches a model. The wiring under it mirrors [PrahaPeakArmsRunTest]'s: a test module that
 * includes [testModuleFull] and the closed-port module as the `KoinTestBase` override module.
 * The tripwire is a unit-level test on purpose: it catches the load-order regression without any
 * run, where an included module's duplicate binding silently won.
 */
@DisplayName("PrahaPeakArmsRunTest's Koin setup resolves the closed Ollama port (R51)")
class PrahaPeakArmsOllamaEndpointTest : KoinTestBase() {
	override fun getTestModule(): Module = module { includes(testModuleFull) }

	/** R51: the closed Ollama port wins over whatever the included modules bind. */
	override fun getOverrideModule(): Module = closedOllamaEndpointModule

	@Test
	fun `the ollama endpoint resolves to the closed local port`() {
		assertThat(get<OllamaExecutorConfig>().ollamaEndpoint, name = "ollama endpoint")
			.isEqualTo(CLOSED_OLLAMA_ENDPOINT)
	}
}
