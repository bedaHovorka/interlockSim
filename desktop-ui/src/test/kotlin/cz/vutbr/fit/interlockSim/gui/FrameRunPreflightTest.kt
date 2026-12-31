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

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelAvailability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelShowReply
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.HOLD_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModelfileHashSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import org.koin.test.get
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The frame's side of the LLM run preflight (Issue #1626 review): a failed preflight enables Start again, whose fresh
 * context reads `/api/show` again; a Stop or a replaced context cancels a pending preflight, so its late verdict
 * neither starts a run nor shows a dialog, and the next Start runs its own preflight.
 *
 * Needs a display ([AbstractFrameTestBase]). The run's `/api/show` read comes from a scripted source, and the
 * executor points at a closed port: no live Ollama is called.
 */
@DisplayName("Frame: the LLM run preflight's retry and cancel (Issue #1626)")
class FrameRunPreflightTest : AbstractFrameTestBase() {
	private lateinit var frame: Frame

	/** One step per `/api/show` read, in order; an empty queue passes at once. */
	private val reads = ConcurrentLinkedQueue<() -> ModelShowReply>()
	private val presented: MutableList<String> = Collections.synchronizedList(mutableListOf())
	private val opened = mutableListOf<SimulationContext>()

	@BeforeEach
	override fun setUp() {
		super.setUp()
		getKoin().loadModules(
			listOf(
				module {
					single<OllamaExecutorConfig> { OllamaExecutorConfig(ollamaEndpoint = CLOSED_OLLAMA_ENDPOINT) }
					single<ModelfileHashSource> {
						object : ModelfileHashSource {
							override fun fetch(tag: String) = testModelfileHashSource.fetch(tag)

							override fun show(tag: String): ModelShowReply = reads.poll()?.invoke() ?: testModelfileHashSource.show(tag)
						}
					}
				}
			),
			allowOverride = true
		)
		runOnEDT {
			frame = Frame()
			frame.preflightFailurePresenter = PreflightFailurePresenter { presented += it }
			frames.add(frame)
		}
	}

	@AfterEach
	override fun tearDown() {
		if (this::frame.isInitialized) frame.stopSimulationAndAwaitStopped()
		opened.forEach { it.close() }
		super.tearDown()
	}

	private fun llmContext(): SimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI
		).also { opened += it }

	private fun unreachable(): ModelShowReply =
		ModelShowReply(
			testModelfileHashSource.fetch(TAG),
			ModelAvailability.Unreachable("Connection refused")
		)

	private fun passing(): ModelShowReply = testModelfileHashSource.show(TAG)

	/** A read that waits for [release], then returns [reply]; [returned] opens once it returned. */
	private fun held(
		release: CountDownLatch,
		returned: CountDownLatch,
		reply: () -> ModelShowReply
	): () -> ModelShowReply =
		{
			release.await(HOLD_GUARD_SECONDS, TimeUnit.SECONDS)
			reply().also { returned.countDown() }
		}

	private fun isRunning(): Boolean {
		var running = false
		runOnEDT { running = frame.simulationController.isRunning() }
		return running
	}

	private fun awaitRunning() {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_GUARD_SECONDS)
		while (!isRunning()) {
			check(System.nanoTime() < deadline) { "No run started within $HANG_GUARD_SECONDS s" }
			Thread.sleep(POLL_MILLIS)
		}
	}

	/** Waits until the held read [returned] and its verdict had time to reach the EDT. */
	private fun settle(returned: CountDownLatch) {
		assertThat(returned.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), name = "the held read returned").isTrue()
		Thread.sleep(SETTLE_MILLIS)
		runOnEDT { }
	}

	private fun startAgainEnabled(): Boolean {
		var enabled = false
		runOnEDT { enabled = (frame.jMenuBar as MenuBar).startAgainEnabled }
		return enabled
	}

	@Test
	fun `a failed preflight enables Start again, whose fresh read passes and starts the run`() {
		val returned = CountDownLatch(1)
		reads += held(CountDownLatch(0), returned, ::unreachable)
		val recipe = RunRecipe { llmContext() }
		val first = llmContext()

		runOnEDT {
			frame.setContext(first)
			frame.startSimulation(ExampleNames.SHUNTING_LOOP_AI, recipe)
		}
		settle(returned)
		awaitTrueWithin("the failure was not shown", HANG_GUARD_MILLIS) { presented.isNotEmpty() }

		assertThat(presented.size, name = "dialogs").isEqualTo(1)
		assertThat(isRunning(), name = "running after the failure").isFalse()
		assertThat(startAgainEnabled(), name = "Start again after the failure").isTrue()

		runOnEDT { frame.startAgain() }
		awaitRunning()
	}

	@Test
	fun `Stop during a pending preflight cancels it, so its late pass starts no run`() {
		val release = CountDownLatch(1)
		val returned = CountDownLatch(1)
		reads += held(release, returned, ::passing)

		try {
			runOnEDT {
				frame.setContext(llmContext())
				frame.startSimulation(ExampleNames.SHUNTING_LOOP_AI)
				frame.stopSimulation()
			}
		} finally {
			release.countDown()
		}
		settle(returned)

		assertThat(isRunning(), name = "running after Stop and a late pass").isFalse()
		assertThat(presented, name = "dialogs").isEmpty()
	}

	@Test
	fun `a replaced context cancels its preflight, the late failure shows no dialog and the new Start runs`() {
		val release = CountDownLatch(1)
		val returned = CountDownLatch(1)
		reads += held(release, returned, ::unreachable)
		// Built in this order: each context starts its one read while it is built, and the first takes the held one.
		val first = llmContext()
		val second = llmContext()

		try {
			runOnEDT {
				frame.setContext(first)
				frame.startSimulation(ExampleNames.SHUNTING_LOOP_AI)
				frame.setContext(second)
				frame.startSimulation(ExampleNames.SHUNTING_LOOP_AI)
			}
			awaitRunning()
		} finally {
			release.countDown()
		}
		settle(returned)

		assertThat(presented, name = "dialogs of the replaced context").isEmpty()
		var shown: SimulationContext? = null
		runOnEDT { shown = frame.shownSimulationContext }
		assertThat(shown === second, name = "the new context is shown").isTrue()
	}

	private companion object {
		const val TAG = "qwen2.5:7b-instruct"
		const val CLOSED_OLLAMA_ENDPOINT = "http://127.0.0.1:9"
		const val POLL_MILLIS = 20L
		const val SETTLE_MILLIS = 300L
	}
}
