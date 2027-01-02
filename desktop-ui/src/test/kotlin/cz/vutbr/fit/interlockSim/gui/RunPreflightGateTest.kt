/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.LlmRunPreflight
import cz.vutbr.fit.interlockSim.dispatcher.PreflightVerdict
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * The GUI side of the LLM run preflight (Issue #1626), headless: a Start of an LLM run checks off the EDT and, on a
 * failure, calls the preflight-failure presenter on the EDT with the message and starts no run. The real dialog is
 * the manual check's.
 */
@DisplayName("RunPreflightGate: the GUI preflight (Issue #1626)")
class RunPreflightGateTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
	private val done = CountDownLatch(1)

	private val presenter =
		PreflightFailurePresenter { message ->
			events += "present on EDT=${SwingUtilities.isEventDispatchThread()}: $message"
			done.countDown()
		}

	private fun llmContext(): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI
		).tracked()

	private fun startOnEdt(
		gate: RunPreflightGate,
		context: DefaultSimulationContext
	) {
		SwingUtilities.invokeAndWait {
			gate.startAfterPreflight(context) {
				events += "start on EDT=${SwingUtilities.isEventDispatchThread()}"
				done.countDown()
			}
		}
		assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS), name = "the gate answered").isTrue()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `Ollama down at start calls the presenter with the message and starts no run`() {
		getKoin().loadModules(
			listOf(
				module {
					single<OllamaExecutorConfig> { OllamaExecutorConfig(ollamaEndpoint = CLOSED_OLLAMA_ENDPOINT) }
					single<ModelfileHashSource> { OllamaModelfileHashSource(CLOSED_OLLAMA_ENDPOINT) }
				}
			),
			allowOverride = true
		)

		startOnEdt(RunPreflightGate(presenter), llmContext())

		assertThat(events.size, name = "one event").isEqualTo(1)
		assertThat(events.single()).contains("present on EDT=true: LLM preflight failed")
		assertThat(events.single()).contains("OLLAMA_BASE_URL")
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `the check runs off the EDT and a passed preflight starts the run on the EDT`() {
		val checkedOnEdt = mutableListOf<Boolean>()
		val gate =
			RunPreflightGate(presenter, check = { scope ->
				checkedOnEdt += SwingUtilities.isEventDispatchThread()
				LlmRunPreflight.check(scope)
			})

		startOnEdt(gate, llmContext())

		assertThat(checkedOnEdt, name = "checked on the EDT").containsExactly(false)
		assertThat(events).containsExactly("start on EDT=true")
		assertThat(gate.isPending).isFalse()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a model without tools reaches the presenter, not the run`() {
		val gate =
			RunPreflightGate(presenter, check = { PreflightVerdict.Failed("LLM preflight failed: no tools") })

		startOnEdt(gate, llmContext())

		assertThat(events).containsExactly("present on EDT=true: LLM preflight failed: no tools")
	}

	@Test
	fun `a rule-based run starts at once, with no preflight`() {
		val ruleBased =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopExample",
				ExampleNames.SHUNTING_LOOP
			).tracked()
		val checks = mutableListOf<Unit>()
		val gate =
			RunPreflightGate(presenter, check = {
				checks += Unit
				null
			})

		startOnEdt(gate, ruleBased)

		assertThat(checks, name = "preflight checks").isEmpty()
		assertThat(events).containsExactly("start on EDT=true")
	}

	/** A gate whose checks wait in [tasks] until the test runs them; the verdict comes back on the calling thread. */
	private fun manualGate(
		tasks: MutableList<Runnable>,
		verdict: () -> PreflightVerdict?
	) = RunPreflightGate(presenter, worker = { tasks += it }, toEdt = { it() }, check = { verdict() })

	private fun recordStart(name: String): () -> Unit = { events += "start $name" }

	@Test
	fun `a failed preflight calls onRefused after the presenter, a passed one does not`() {
		val tasks = mutableListOf<Runnable>()
		var verdict: PreflightVerdict = PreflightVerdict.Failed("LLM preflight failed: down")
		val gate = manualGate(tasks) { verdict }

		gate.startAfterPreflight(llmContext(), onRefused = { events += "refused" }, start = recordStart("first"))
		tasks.removeFirst().run()
		verdict = PreflightVerdict.Passed
		gate.startAfterPreflight(llmContext(), onRefused = { events += "refused" }, start = recordStart("retry"))
		tasks.removeFirst().run()

		assertThat(events).containsExactly("present on EDT=false: LLM preflight failed: down", "refused", "start retry")
	}

	@Test
	fun `a cancelled preflight's late pass starts no run`() {
		val tasks = mutableListOf<Runnable>()
		val gate = manualGate(tasks) { PreflightVerdict.Passed }

		gate.startAfterPreflight(llmContext(), start = recordStart("first"))
		assertThat(gate.cancel(), name = "was pending").isTrue()
		tasks.single().run()

		assertThat(events, name = "starts and dialogs").isEmpty()
		assertThat(gate.isPending).isFalse()
	}

	@Test
	fun `a cancelled preflight's late failure shows no dialog`() {
		val tasks = mutableListOf<Runnable>()
		val gate = manualGate(tasks) { PreflightVerdict.Failed("LLM preflight failed: obsolete") }

		gate.startAfterPreflight(llmContext(), start = recordStart("first"))
		gate.cancel()
		tasks.single().run()

		assertThat(events, name = "starts and dialogs").isEmpty()
	}

	@Test
	fun `after a cancel the next Start runs its own preflight and starts, and the stale verdict is dropped`() {
		val tasks = mutableListOf<Runnable>()
		val gate = manualGate(tasks) { PreflightVerdict.Passed }

		gate.startAfterPreflight(llmContext(), start = recordStart("first"))
		gate.cancel()
		gate.startAfterPreflight(llmContext(), start = recordStart("second"))
		tasks[1].run()
		tasks[0].run()

		assertThat(events).containsExactly("start second")
		assertThat(gate.cancel(), name = "pending after both verdicts").isFalse()
	}

	@Test
	fun `an Error from the check ends the wait, is reported, and the next Start works (#2015)`() {
		val tasks = mutableListOf<Runnable>()
		var broken = true
		val gate =
			manualGate(tasks) {
				if (broken) throw AssertionError("check broke") else PreflightVerdict.Passed
			}

		gate.startAfterPreflight(llmContext(), onRefused = { events += "refused" }, start = recordStart("first"))
		tasks.removeFirst().run()

		assertThat(gate.isPending, name = "still pending").isFalse()
		broken = false
		gate.startAfterPreflight(llmContext(), start = recordStart("retry"))
		tasks.removeFirst().run()
		assertThat(events).containsExactly(
			"present on EDT=false: LLM preflight failed: check broke",
			"refused",
			"start retry"
		)
	}

	@Test
	fun `a worker that cannot be started leaves no preflight pending (#2015)`() {
		val gate = RunPreflightGate(presenter, worker = { throw OutOfMemoryError("no thread") })

		assertFailure { gate.startAfterPreflight(llmContext(), start = recordStart("first")) }
			.isInstanceOf(OutOfMemoryError::class)

		assertThat(gate.isPending, name = "still pending").isFalse()
		assertThat(events).isEmpty()
	}

	private companion object {
		const val CLOSED_OLLAMA_ENDPOINT = "http://127.0.0.1:9"
		const val WAIT_SECONDS = 30L
	}
}
