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
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CleanRunRule
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunSnapshotStore
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndClassification
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The headless `example` mode when the run ends on an `errorStop` near the horizon (Issue #1724).
 *
 * `errorStop` calls `stop()`, which recorded a graceful end, so nothing was thrown and the 5 % horizon tolerance of
 * `RunCompletionCheck` turned an error stop at 590 s of 600 s into a natural completion. Now `errorStop` records its
 * error as the run's one end cause before it stops the kernel; the tolerance stays for graceful stops only.
 *
 * @since Issue #1724
 */
@DisplayName("Main.runExample: an errorStop near the horizon is terminated early, a graceful stop is complete")
class MainRunExampleErrorStopTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	/** A main process that stops its run at [stopAt] simulated seconds, with an error or gracefully. */
	private class StoppingMainProcess(
		private val context: DefaultSimulationContext,
		private val stopAt: Double,
		private val withError: Boolean
	) : LoopProcess() {
		private var stopped = false

		override suspend fun iteration() {
			if (stopped) return
			hold(stopAt)
			stopped = true
			if (withError) {
				context.errorStop(IllegalStateException("error stop injected by the test"))
			} else {
				context.stop()
			}
		}

		override suspend fun interLoopSleep() {
			hold(1.0)
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `an errorStop at 590 s of 600 s is terminated early with exit code 1 and a not-clean run JSON`(
		@TempDir root: Path
	) {
		val name = ExampleNames.MULTI_TRAIN_LOOP
		val context = registeredRun(name, root)
		context.setMainProcess(StoppingMainProcess(context, ERROR_STOP_AT, withError = true))

		val outcome = get<Main>().runExampleContext(context, END_TIME.toDouble(), name)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.TERMINATED_EARLY)
		assertThat(outcome.exitCode, name = "exit code").isEqualTo(1)
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		assertThat(snapshot.endCause, name = "end cause").isEqualTo(RunEndCause.TERMINATED_EARLY)
		assertThat(snapshot.completedNaturally, name = "completedNaturally").isFalse()
		assertThat(CleanRunRule.violations(snapshot), name = "clean-run violations")
			.contains(CleanRunRule.Violation.NOT_NATURAL_COMPLETION)
		assertThat(snapshot.railwayOutcome.endClassification, name = "end classification")
			.isEqualTo(RunEndClassification.TERMINATED_EARLY)
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a graceful stop at 597 s of 600 s stays completed within the tolerance`(
		@TempDir root: Path
	) {
		val name = ExampleNames.MULTI_TRAIN_LOOP
		val context = registeredRun(name, root)
		context.setMainProcess(StoppingMainProcess(context, GRACEFUL_STOP_AT, withError = false))

		val outcome = get<Main>().runExampleContext(context, END_TIME.toDouble(), name)

		assertThat(outcome, name = "outcome").isEqualTo(RunOutcome.COMPLETED)
		assertThat(outcome.exitCode, name = "exit code").isEqualTo(0)
		val snapshot = DefaultRunSnapshotStore(root).readAll(root).single()
		// The fixture's railway moves no train, so #930 downgrades the natural end to STARVED; what this twin pins is
		// that the graceful stop is not an early end.
		assertThat(snapshot.endCause, name = "end cause").isNotEqualTo(RunEndCause.TERMINATED_EARLY)
	}

	/** The error stop is the run's one end cause: the context's recorded end names it (first writer wins). */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `errorStop is recorded as the run's end cause, not as a graceful end`(
		@TempDir root: Path
	) {
		val name = ExampleNames.MULTI_TRAIN_LOOP
		val context = registeredRun(name, root)
		context.setMainProcess(StoppingMainProcess(context, ERROR_STOP_AT, withError = true))

		get<Main>().runExampleContext(context, END_TIME.toDouble(), name)

		assertThat(context.runEnd.value?.failure, name = "recorded end failure").isNotNull()
	}

	/** A headless run of [name] whose run JSON persists under [root]. */
	private fun registeredRun(
		name: String,
		root: Path
	): DefaultSimulationContext {
		val factory = checkNotNull(get<ExampleRegistry>().examples[name])
		return (factory(get<SimulationContextFactory>(), arrayOf("example", name, END_TIME)) as DefaultSimulationContext)
			.also {
				it.scope.declare(DispatcherRunConfig(runId = RUN_ID, runsRoot = root.toString()))
				it.scope.declare<RunSnapshotStore>(DefaultRunSnapshotStore(root))
			}
	}

	private companion object {
		const val END_TIME = "600"
		const val ERROR_STOP_AT = 590.0
		const val GRACEFUL_STOP_AT = 597.0
		const val RUN_ID = "sweep-ex-multiTrainLoop_r01"
	}
}
