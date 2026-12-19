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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.testutil.TEST_MODELFILE_SHA256
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModelfileHashSourceModule
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.mp.KoinPlatform
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * Owner ruling R52 (Issue #1587): the dispatcher dock names the model of an LLM run (its model tag as the run JSON
 * records it, and its profile id) from the start of the run, read from the declared profile with no call to Ollama;
 * a rule-based run shows no model. Headless: the panel is built without a frame, so CI runs it.
 */
@DisplayName("The dispatcher dock names the model of an LLM run (R52, Issue #1587)")
class DispatcherModelLineTest {
	private val contexts = mutableListOf<DefaultSimulationContext>()

	private fun start(vararg extra: Module) {
		startKoin { modules(listOf(testModuleFull, testModelfileHashSourceModule) + extra) }
	}

	@AfterEach
	fun tearDown() {
		try {
			contexts.forEach { it.close() }
		} finally {
			stopKoin()
		}
	}

	private fun example(
		factoryMethod: String,
		name: String
	): DefaultSimulationContext {
		val koin = KoinPlatform.getKoin()
		return createExampleContext(koin.get<ExampleRegistry>(), koin.get<SimulationContextFactory>(), factoryMethod, name)
			.also { contexts += it }
	}

	private fun lineOf(context: DefaultSimulationContext): String {
		val panel = DispatcherControlPanel()
		SwingUtilities.invokeAndWait { DispatcherModelLine.bind(panel, context) }
		// A mismatch update is posted to the EDT when the measured read completes: let it run.
		context.scope.get<ModelProfileHolder>().awaitBlocking()
		SwingUtilities.invokeAndWait { }
		return panel.modelText
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `an LLM example shows its model tag and profile id`() {
		start()
		val context = example("createShuntingLoopAIGuiExample", ExampleNames.SHUNTING_LOOP_AI)

		assertThat(lineOf(context)).isEqualTo("Model: qwen2.5:7b-instruct - profile qwen25-7b-instruct")
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `a rule-based example shows no model`() {
		start()
		val context = example("createShuntingLoopGuiExample", ExampleNames.SHUNTING_LOOP)

		assertThat(lineOf(context)).isEqualTo(DispatcherModelLine.NO_MODEL)
		assertThat(context.scope.publishedOrNull<DispatcherModelProfile>(), name = "a rule-based run reads no profile")
			.isEqualTo(null)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `a measured part that does not match the profile is said on the line`() {
		// The test source reports no num_predict; a profile that expects 8192 does not match.
		val expectsACap =
			checkNotNull(DispatcherModelProfiles.shipped.byTag("qwen2.5:7b-instruct"))
				.copy(expectedNumPredict = 8192, provisional = true)
		start(module { single<DispatcherModelProfile> { expectsACap } })
		val context = example("createShuntingLoopAIGuiExample", ExampleNames.SHUNTING_LOOP_AI)

		assertThat(lineOf(context))
			.isEqualTo(
				"Model: qwen2.5:7b-instruct - profile qwen25-7b-instruct" + DispatcherModelLine.PROVISIONAL +
					DispatcherModelLine.MISMATCH
			)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `the run record holds the declared profile and its match`() {
		start()
		val context = example("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI)

		val profile =
			checkNotNull(
				context.scope
					.get<DispatcherRunRecorder>()
					.snapshot()
					.modelProfile
			)

		assertThat(profile.tag).isEqualTo("qwen2.5:7b-instruct")
		assertThat(profile.modelfileSha256).isEqualTo(TEST_MODELFILE_SHA256)
		assertThat(profile.profileId).isEqualTo("qwen25-7b-instruct")
		assertThat(profile.numCtx).isEqualTo(16_384L)
		assertThat(profile.idleBoundSimSeconds).isEqualTo(300.0)
		assertThat(profile.profileMatch).isEqualTo(true)
	}

	/**
	 * The declared profile is resolved at wiring, synchronously: building an LLM example does not wait for the
	 * measured read of [ModelProfileHolder], here one that does not answer until the test releases it.
	 */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `building an LLM example does not wait for the measured read`() {
		val release = CountDownLatch(1)
		val blocking =
			ModelfileHashSource { tag ->
				release.await(20, TimeUnit.SECONDS)
				ModelProfileRecord(tag, TEST_MODELFILE_SHA256, numPredict = null)
			}
		start(module { single<ModelfileHashSource> { blocking } })
		try {
			val context = example("createShuntingLoopAIGuiExample", ExampleNames.SHUNTING_LOOP_AI)
			val holder = context.scope.get<ModelProfileHolder>()

			assertThat(holder.isStarted).isTrue()
			assertThat(holder.isComplete, name = "the measured read is still running").isFalse()
			val declared = context.scope.publishedOrNull<DispatcherModelProfile>()
			assertThat(declared).isNotNull().isSameInstanceAs(context.scope.get<DispatcherModelProfile>())
			assertThat(context.scope.get<OllamaExecutorConfig>().modelName).isEqualTo(declared?.derivedTag)
			val panel = DispatcherControlPanel()
			SwingUtilities.invokeAndWait { DispatcherModelLine.bind(panel, context) }
			assertThat(panel.modelText).isEqualTo("Model: qwen2.5:7b-instruct - profile qwen25-7b-instruct")
		} finally {
			release.countDown()
		}
	}

	/**
	 * kotlin-tech-lead Phase 4 F4: the measured read of a run completes late (a slow Ollama) after the dock was bound
	 * to the next run. The old run's mismatch must not overwrite the line of the run the dock now shows.
	 */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	fun `a late mismatch of an earlier run does not overwrite the line of the run shown now`() {
		val release = CountDownLatch(1)
		val blocking =
			ModelfileHashSource { tag ->
				release.await(20, TimeUnit.SECONDS)
				ModelProfileRecord(tag, TEST_MODELFILE_SHA256, numPredict = null)
			}
		// The test source reports no num_predict; a profile that expects 8192 does not match.
		val expectsACap =
			checkNotNull(DispatcherModelProfiles.shipped.byTag("qwen2.5:7b-instruct")).copy(expectedNumPredict = 8192)
		start(module { single<ModelfileHashSource> { blocking } }, module { single<DispatcherModelProfile> { expectsACap } })
		val earlier = example("createShuntingLoopAIGuiExample", ExampleNames.SHUNTING_LOOP_AI)
		val now = example("createShuntingLoopGuiExample", ExampleNames.SHUNTING_LOOP)
		val panel = DispatcherControlPanel()
		// Registered before the binds, so it runs after their completion actions (a future runs its dependents last
		// in, first out) and posts to the EDT behind whatever they post.
		val posted = CountDownLatch(1)
		earlier.scope.get<ModelProfileHolder>().whenComplete { SwingUtilities.invokeLater { posted.countDown() } }
		SwingUtilities.invokeAndWait { DispatcherModelLine.bind(panel, earlier) }
		SwingUtilities.invokeAndWait { DispatcherModelLine.bind(panel, now) }

		release.countDown()
		assertThat(posted.await(20, TimeUnit.SECONDS), name = "the measured read completed").isTrue()

		assertThat(panel.modelText).isEqualTo(DispatcherModelLine.NO_MODEL)
	}

	@Test
	fun `the shipped ThinkingCap profile shows as provisional`() {
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byId("thinkingcap-qwen-dispatcher"))

		assertThat(DispatcherModelLine.of(profile))
			.isEqualTo(
				"Model: thinkingcap-qwen-dispatcher:latest - profile thinkingcap-qwen-dispatcher" +
					DispatcherModelLine.PROVISIONAL
			)
	}

	/**
	 * Fix round 2 of #1587 (reviewer Minor 4): `matches` fails on the Modelfile hash and on `num_predict`,
	 * so the suffix it adds to the line says both, not the Modelfile alone.
	 */
	@Test
	fun `the mismatch suffix names the Modelfile or num_predict`() {
		assertThat(DispatcherModelLine.MISMATCH)
			.isEqualTo(" - Ollama reports something the profile does not expect (Modelfile or num_predict)")
	}
}
