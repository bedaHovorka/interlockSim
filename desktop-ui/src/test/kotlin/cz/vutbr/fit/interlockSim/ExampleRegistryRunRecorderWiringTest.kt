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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_MILLIS
import cz.vutbr.fit.interlockSim.testutil.HANG_GUARD_SECONDS
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TEST_MODELFILE_SHA256
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Wiring regression test for the SP2c.22/23 run-recording pipeline
 * (Issue #847 round 4, finding R4-5).
 *
 * ## What was broken
 *
 * `RunSnapshotStore.write()` had **zero** production callers and no Koin binding at all, so
 * `build/reports/dispatcher-runs/` was never created by any run and SP2c.23's cross-run aggregator
 * (#846) had no producer whatsoever — `dispatcherReliabilityReport` always rendered an all-zero
 * report from an empty directory.
 *
 * `DispatcherRunRecorder` fared little better: the GUI called `finish()`, but nothing ever called
 * `onTick` or `onActionOutcome`, so what it froze was an all-zero snapshot that was then discarded.
 *
 * And the binding hard-coded `arm = RULE_BASED, model = ""` for **every** context, so even a working
 * pipeline would have filed every LLM run under `dispatcher-runs/rule_based/` — silently merging the
 * two arms whose comparison is the entire point of A4.
 *
 * @since Issue #847 (round 4)
 */
@DisplayName("ExampleRegistry wires the per-run recorder and snapshot store")
class ExampleRegistryRunRecorderWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun createExample(
		factoryMethod: String,
		exampleName: String
	): DefaultSimulationContext {
		val registry = get<ExampleRegistry>()
		return createExampleContext(registry, get<SimulationContextFactory>(), factoryMethod, exampleName, "60")
	}

	/**
	 * Both the console ([createShuntingLoopAIExample]) and GUI ([createShuntingLoopAIGuiExample])
	 * AI examples must override the Koin-default RULE_BASED recorder with the LLM_TOOL_CALLING arm
	 * and a real model, so the per-run JSON is not mislabeled (#847 / #928).
	 */
	private fun assertRecordsUnderLlmArm(factoryMethod: String) {
		val context = createExample(factoryMethod, ExampleNames.SHUNTING_LOOP_AI)
		val recorder = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>())

		val snapshot = recorder.snapshot()

		assertThat(snapshot.arm, "recorded arm").isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(snapshot.params.model, "recorded model").isNotEmpty()
		// Issue #1342: the model profile is read at run start from the bound ModelfileHashSource.
		assertThat(snapshot.modelProfile?.tag, "model profile tag").isEqualTo(snapshot.params.model)
		assertThat(snapshot.modelProfile?.modelfileSha256, "model profile hash").isEqualTo(TEST_MODELFILE_SHA256)
	}

	@Test
	@DisplayName("a snapshot store is resolvable, so a finished run has somewhere to be written")
	fun snapshotStoreIsBound() {
		val context = createExample("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI)

		assertThat(context.scope.getOrNull<RunSnapshotStore>()).isNotNull()
	}

	@Test
	@DisplayName("the AI example records under the LLM arm, not the hard-coded rule-based default")
	fun aiExampleRecordsUnderTheLlmArm() = assertRecordsUnderLlmArm("createShuntingLoopAIExample")

	@Test
	@DisplayName("the GUI AI example records under the LLM arm, not the hard-coded rule-based default")
	fun guiAiExampleRecordsUnderTheLlmArm() {
		// Issue #928: createShuntingLoopAIGuiExample never declared the LLM_TOOL_CALLING recorder
		// override that createShuntingLoopAIExample (the console variant) has had since #847 round 4,
		// so every GUI shuntingLoopAI run fell through to the Koin-default RULE_BASED binding and was
		// written to disk mislabeled, polluting measurement data.
		assertRecordsUnderLlmArm("createShuntingLoopAIGuiExample")
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("the rule-based example still records under the rule-based arm")
	fun ruleBasedExampleRecordsUnderTheRuleBasedArm() {
		val context = createExample("createShuntingLoopExample", ExampleNames.SHUNTING_LOOP)
		val recorder = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>())

		assertThat(recorder.snapshot().arm, "recorded arm").isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(recorder.snapshot().modelProfile, "a rule-based run has no model profile").isNull()
	}

	/**
	 * Two contexts must never share a recorder — a run's identity is one context lifetime
	 * (SP2c.22), and a shared instance would merge two runs' counters into one JSON.
	 */
	@Test
	@DisplayName("each context gets its own recorder with its own run id")
	fun recordersAreIndependentPerContext() {
		val first =
			checkNotNull(
				createExample("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI).scope.getOrNull<DispatcherRunRecorder>()
			)
		val second =
			checkNotNull(
				createExample("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI).scope.getOrNull<DispatcherRunRecorder>()
			)

		assertThat(first.runId == second.runId, "two contexts share a runId").isEqualTo(false)
	}

	// ── Issue #1531: the model-profile read is off the example constructor ──────────────────

	/** Replaces the test modules' instant [ModelfileHashSource] fake for one test. */
	private fun bindModelfileHashSource(source: ModelfileHashSource) {
		getKoin().loadModules(listOf(module { single<ModelfileHashSource> { source } }), allowOverride = true)
	}

	/**
	 * A source that counts [entered] down when its fetch begins, then blocks until [release] opens
	 * and answers like the test fake; it gives up after [SLOW_SOURCE_MILLIS] so a constructor that
	 * still waits for it cannot hang the test.
	 */
	private fun blockingSource(
		release: CountDownLatch,
		entered: CountDownLatch = CountDownLatch(1)
	): ModelfileHashSource =
		ModelfileHashSource { tag ->
			entered.countDown()
			release.await(SLOW_SOURCE_MILLIS, TimeUnit.MILLISECONDS)
			ModelProfileRecord(tag, TEST_MODELFILE_SHA256, numPredict = null)
		}

	private fun countingSource(fetches: AtomicInteger): ModelfileHashSource =
		ModelfileHashSource { tag ->
			fetches.incrementAndGet()
			ModelProfileRecord(tag, TEST_MODELFILE_SHA256, numPredict = null)
		}

	/** Runs the context's installed driver loop to its end; the run is not active, so no cycle runs. */
	private fun runDriverLoop(context: DefaultSimulationContext) {
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull()) { "no driver loop installed" }
		runBlocking { driverLoop.run() }
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("building an LLM example does not wait for a slow model-profile read")
	fun llmExampleConstructionDoesNotBlockOnTheRead() {
		for (factoryMethod in listOf("createShuntingLoopAIExample", "createShuntingLoopAIGuiExample")) {
			val release = CountDownLatch(1)
			bindModelfileHashSource(blockingSource(release))

			val context = createExample(factoryMethod, ExampleNames.SHUNTING_LOOP_AI)
			val holder = context.scope.get<ModelProfileHolder>()

			// The source is still blocked, so a constructor that waited for it could not have
			// returned with the read incomplete. No wall-clock bound: it would flake under CI load.
			assertThat(holder.isStarted, "$factoryMethod read started before the run").isTrue()
			assertThat(holder.isComplete, "$factoryMethod read done early").isFalse()
			release.countDown()
			val snapshot = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>()).snapshot()
			assertThat(snapshot.modelProfile, "$factoryMethod first snapshot profile")
				.isEqualTo(
					// Issue #1587: the measured read joined with the run's declared model profile.
					context.scope.get<DispatcherModelProfile>().recordOf(
						ModelProfileRecord(snapshot.params.model, TEST_MODELFILE_SHA256, numPredict = null)
					)
				)
		}
	}

	@Test
	@DisplayName("the driver loop does not start its first cycle before the read is complete")
	fun driverLoopWaitsForTheRead() {
		val release = CountDownLatch(1)
		val entered = CountDownLatch(1)
		bindModelfileHashSource(blockingSource(release, entered))
		// The holder's production read bound (10 s) is shorter than the observer window below: give the
		// holder a bound that outlasts the window, so a starved test thread cannot let the read end before
		// the check that the driver waits. Same shape as the LostOllamaCiGateTest holder override.
		getKoin().loadModules(
			listOf(
				module {
					scope<DefaultSimulationContext> { scoped { ModelProfileHolder(awaitBound = READ_BOUND) } }
				}
			),
			allowOverride = true
		)
		val context = createExample("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI)
		val holder = context.scope.get<ModelProfileHolder>()

		val driver = thread(name = "test-driver") { runDriverLoop(context) }
		assertThat(entered.await(HANG_GUARD_SECONDS, TimeUnit.SECONDS), "the read reached the source").isTrue()
		driver.join(300)

		assertThat(driver.isAlive, "driver waits while the read runs").isTrue()
		release.countDown()
		driver.join(HANG_GUARD_MILLIS)
		assertThat(driver.isAlive, "driver still waiting after the read ended").isFalse()
		assertThat(holder.isComplete, "read complete when the driver loop got past it").isTrue()
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a failed model-profile read is recorded as absent and the example still builds")
	fun failedReadIsRecordedAbsent() {
		bindModelfileHashSource { error("connection refused") }

		val context = createExample("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI)
		val snapshot = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>()).snapshot()

		assertThat(snapshot.modelProfile)
			.isEqualTo(
				// Issue #1587: joined with the declared profile; an absent read has no profileMatch.
				context.scope.get<DispatcherModelProfile>().recordOf(
					ModelProfileRecord(snapshot.params.model, modelfileSha256 = null, numPredict = null)
				)
			)
		assertThat(snapshot.modelProfile?.profileMatch, "not measured").isNull()
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("an LLM run reads its model profile exactly once")
	fun llmRunFetchesOnce() {
		val fetches = AtomicInteger()
		bindModelfileHashSource(countingSource(fetches))

		val context = createExample("createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI)
		runDriverLoop(context)
		val recorder = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>())
		recorder.snapshot()
		recorder.snapshot()
		recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(fetches.get(), "fetch calls").isEqualTo(1)
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	@DisplayName("a rule-based run makes no model-profile read")
	fun ruleBasedRunDoesNotFetch() {
		val fetches = AtomicInteger()
		bindModelfileHashSource(countingSource(fetches))

		val context = createExample("createShuntingLoopExample", ExampleNames.SHUNTING_LOOP)
		context.scope.agentDriverLoopOrNull()?.let { runBlocking { it.run() } }
		val recorder = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>())
		recorder.snapshot()
		recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(fetches.get(), "fetch calls").isEqualTo(0)
		assertThat(context.scope.get<ModelProfileHolder>().awaitBlocking(), "rule-based profile").isNull()
	}

	private companion object {
		/** How long the slow fake blocks at most, so a regressed constructor cannot hang the run. Twice
		 * the shared wait guard: the observer window of `driverLoopWaitsForTheRead` (one guard) ends well
		 * before the fake gives up, so a starved test thread cannot let the read end early.
		 */
		const val SLOW_SOURCE_MILLIS = 2 * HANG_GUARD_MILLIS

		/** The read bound of the holder in the driver test: as long as the fake hold, for the same reason
		 * (the production bound of 10 s is shorter than the observer window). Never recorded; the read
		 * ends through the released fake.
		 */
		val READ_BOUND: Duration = Duration.ofMillis(SLOW_SOURCE_MILLIS)
	}
}
