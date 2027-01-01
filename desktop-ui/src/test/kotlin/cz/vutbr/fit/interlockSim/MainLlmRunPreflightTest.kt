/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.watchdog.PREFLIGHT_FAILED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.LlmRunPreflight
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.PreflightVerdict
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.MockOllamaServer
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The CLI side of the LLM run preflight (Issue #1626): `Main.runExampleContext` runs it before the run starts; a
 * failure starts no run, writes no run JSON and ends as [RunOutcome.PREFLIGHT_FAILED], exit code 5. The preflight here
 * is the real one, on the real `/api/show` read, against a [MockOllamaServer] or a closed port; never a live Ollama.
 */
@DisplayName("Main runs the LLM run preflight before an LLM run (Issue #1626)")
class MainLlmRunPreflightTest : KoinTestBase() {
	private val previousRunsRoot: String? = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)

	override fun getTestModule(): Module = testModuleFull

	@AfterEach
	fun restoreRunsRoot() {
		if (previousRunsRoot == null) {
			System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		} else {
			System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previousRunsRoot)
		}
	}

	/** Points the run's Ollama, and its one `/api/show` read, at [endpoint]. */
	private fun useOllamaAt(endpoint: String) {
		getKoin().loadModules(
			listOf(
				module {
					single<OllamaExecutorConfig> { OllamaExecutorConfig(ollamaEndpoint = endpoint) }
					single<ModelfileHashSource> { OllamaModelfileHashSource(endpoint, SHOW_TIMEOUT) }
					// The holder caps the whole read, 10 s in production; on a loaded machine that cap ran out first.
					scope<DefaultSimulationContext> { scoped { ModelProfileHolder(awaitBound = SHOW_TIMEOUT) } }
				}
			),
			allowOverride = true
		)
	}

	private fun llmContext(): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI
		).tracked()

	private fun runIn(root: Path): RunOutcome {
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, root.toString())
		return get<Main>().runExampleContext(llmContext(), END_TIME, ExampleNames.SHUNTING_LOOP_AI)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `Ollama down at start ends as PREFLIGHT_FAILED with exit code 5 and no run JSON`(
		@TempDir root: Path
	) {
		useOllamaAt(CLOSED_OLLAMA_ENDPOINT)

		val outcome = runIn(root)

		assertThat(outcome).isEqualTo(RunOutcome.PREFLIGHT_FAILED)
		assertThat(outcome.exitCode).isEqualTo(PREFLIGHT_FAILED_EXIT_CODE)
		assertThat(PREFLIGHT_FAILED_EXIT_CODE).isEqualTo(5)
		assertThat(DefaultRunSnapshotStore(root).readAll(root), name = "run JSON files").isEmpty()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a model without tools stops before the first tick, on one show request`(
		@TempDir root: Path
	) {
		MockOllamaServer().use { ollama ->
			ollama.capabilities = listOf("completion")
			useOllamaAt(ollama.baseUrl)

			val outcome = runIn(root)

			assertThat(outcome).isEqualTo(RunOutcome.PREFLIGHT_FAILED)
			assertThat(ollama.showRequests, name = "/api/show requests").isEqualTo(1)
			assertThat(ollama.chatRequests, name = "/api/chat requests: no cycle ran").isEqualTo(0)
			assertThat(DefaultRunSnapshotStore(root).readAll(root), name = "run JSON files").isEmpty()
		}
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a tool-capable model passes the real preflight on the run's one show request`() {
		MockOllamaServer().use { ollama ->
			useOllamaAt(ollama.baseUrl)
			val context = llmContext()

			assertThat(LlmRunPreflight.check(context.scope)).isEqualTo(PreflightVerdict.Passed)
			assertThat(ollama.showRequests, name = "/api/show requests").isEqualTo(1)
		}
	}

	@Test
	fun `the test wiring's fake source passes the preflight without Ollama (the CI seam)`() {
		assertThat(LlmRunPreflight.check(llmContext().scope)).isEqualTo(PreflightVerdict.Passed)
	}

	private fun ruleBasedContext(): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopExample",
			ExampleNames.SHUNTING_LOOP
		).tracked()

	@Test
	fun `a rule-based run is no LLM run and is not checked`() {
		assertThat(LlmRunPreflight.check(ruleBasedContext().scope)).isEqualTo(null)
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a rule-based run with an unshipped -D model is not checked and runs`(
		@TempDir root: Path
	) {
		val previousModel = System.getProperty(DispatcherRunConfig.PROP_MODEL)
		System.setProperty(DispatcherRunConfig.PROP_MODEL, UNSHIPPED_MODEL)
		try {
			System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, root.toString())
			assertThat(LlmRunPreflight.check(ruleBasedContext().scope), name = "verdict").isEqualTo(null)
			val outcome = get<Main>().runExampleContext(ruleBasedContext(), END_TIME, ExampleNames.SHUNTING_LOOP)
			assertThat(outcome).isEqualTo(RunOutcome.COMPLETED)
		} finally {
			if (previousModel == null) {
				System.clearProperty(DispatcherRunConfig.PROP_MODEL)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_MODEL, previousModel)
			}
		}
	}

	private companion object {
		const val END_TIME = 60.0

		/**
		 * The bound of the `/api/show` read and of [ModelProfileHolder]'s wait for it, both longer than in production
		 * (`OllamaModelfileHashSource.DEFAULT_TIMEOUT`, `ModelProfileHolder.DEFAULT_AWAIT_BOUND`). It guards against a
		 * hang and claims nothing about speed.
		 */
		val SHOW_TIMEOUT: Duration = Duration.ofSeconds(HANG_GUARD_SECONDS)

		/** A model tag with no shipped profile: resolving its profile throws. */
		const val UNSHIPPED_MODEL = "no-such-model:1b"

		/** A closed local port: nothing answers there. */
		const val CLOSED_OLLAMA_ENDPOINT = "http://127.0.0.1:9"
	}
}
