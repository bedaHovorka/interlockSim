/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.context.ThrottlingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.loadKoinModules
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The queue figures of #1624 on the production wiring (`ExampleRegistry`): an LLM example samples its queues at every
 * control step, so its run JSON carries the queue-depth keys; the rule-based twin has no routing thread and writes
 * them as `null`. The LLM example runs with a silent scripted agent (no Ollama call), so the gauge sees empty queues
 * and the dock's last silent cycle is `NO_TOOL_CALL`.
 */
class QueueDepthRunJsonTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private val silentAgent: KoogDispatchAgent =
		mockk<KoogDispatchAgent>(relaxUnitFun = true).also { coEvery { it.decideAsync(any()) } returns emptyList() }

	private val silentAgentFactory: KoogAgentFactory =
		mockk<KoogAgentFactory>().also {
			coEvery { it.createAgent(any()) } returns silentAgent
			every { it.checkWiring(any()) } just Runs
		}

	@BeforeEach
	fun overrideTheAgentAndTheIdleBound() {
		loadKoinModules(
			module {
				single<DispatcherRunConfig> { DispatcherRunConfig(idleBoundSimSeconds = SHORT_IDLE_BOUND) }
				scope<DefaultSimulationContext> {
					scoped<KoogAgentFactory> { silentAgentFactory }
				}
			}
		)
	}

	private fun run(
		root: Path,
		method: String,
		example: String,
		beforeRun: (DefaultSimulationContext) -> Unit = {}
	): DispatcherRunSnapshot {
		val context =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				method,
				example,
				END_TIME.toInt().toString()
			).tracked()
		context.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
		// Issue #1618: an LLM run's controller is the pacing controller; the user's throttle is its delegate.
		val controller = context.scope.publishedOrNull<SimulationController>()
		(((controller as? PacingSimulationController)?.delegate ?: controller) as? ThrottlingSimulationController)
			?.speedMultiplier = ThrottlingSimulationController.MAX_SPEED
		beforeRun(context)
		get<Main>().runExampleContext(context, END_TIME, example)
		return DefaultRunSnapshotStore(root).readAll(root).single()
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `an LLM example records one queue sample per control step and shows its last silent cycle`(
		@TempDir root: Path
	) {
		lateinit var history: CycleHistory
		lateinit var runtime: DispatcherRuntime
		val snapshot =
			run(root, "createShuntingLoopAIExample", ExampleNames.SHUNTING_LOOP_AI) {
				history = it.scope.get()
				runtime = it.scope.get()
			}

		val high = checkNotNull(snapshot.queueDepthHighDistribution) { "high-level depths of a routed run" }
		val low = checkNotNull(snapshot.queueDepthLowDistribution) { "low-level depths of a routed run" }
		assertThat(high.values.sum(), name = "sampled control steps").isGreaterThan(0L)
		assertThat(low.values.sum(), name = "one low sample per high sample").isEqualTo(high.values.sum())
		// A silent agent hands nothing over: every sample saw empty queues.
		assertThat(high.keys, name = "high depths").isEqualTo(setOf("0"))
		assertThat(low.keys, name = "low depths").isEqualTo(setOf("0"))
		assertThat(snapshot.queueOldestAgeMax, name = "largest oldest age").isEqualTo(0L)
		assertThat(runtime.queueGauge.latest?.high, name = "the dock's high figure").isEqualTo(0)
		assertThat(history.silentCycleBoard.latest?.cause, name = "the dock's last silent cycle")
			.isNotNull()
			.isEqualTo(SilentCycleCause.NO_TOOL_CALL)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `a rule-based example has no routing thread and writes no queue depth`(
		@TempDir root: Path
	) {
		lateinit var runtime: DispatcherRuntime
		val snapshot =
			run(root, "createShuntingLoopExample", ExampleNames.SHUNTING_LOOP) { runtime = it.scope.get() }

		assertThat(snapshot.queueDepthHighDistribution, name = "high").isNull()
		assertThat(snapshot.queueDepthLowDistribution, name = "low").isNull()
		assertThat(snapshot.queueOldestAgeMax, name = "oldest age").isNull()
		// The dock still shows "low 0": the arm's low-level queue is inline, posted and drained in one call.
		assertThat(runtime.queueGauge.latest?.high, name = "no high-level hand-off").isNull()
		assertThat(runtime.queueGauge.latest?.low, name = "low").isEqualTo(0)
	}

	private companion object {
		/** Long enough for the run to start, far shorter than [END_TIME]. */
		const val SHORT_IDLE_BOUND = 20.0
		const val END_TIME = 600.0
	}
}
