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
import assertk.assertions.isNotEmpty
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.delay
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Only `main` may end the process for the run watchdog's engine-liveness trigger (Issue #1485): the headless entry
 * points `Main.runExample`, `Main.runExampleContext` and `Main.loadSim` take an exit action that defaults to `null`,
 * so an in-process caller such as a test can never be ended by the watchdog. The `sim` mode's run calls an injected
 * exit action with code 3 when the trigger ends its run.
 */
@DisplayName("Main: the run watchdog's exit action is null unless main installs it (Issue #1485)")
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MainEngineStallExitTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun multiTrainLoopContext(): DefaultSimulationContext {
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		return factory(get<SimulationContextFactory>(), arrayOf("example", example, END_TIME)) as DefaultSimulationContext
	}

	@Test
	@DisplayName("runExample hands runExampleContext no exit action by default")
	fun runExampleDefaultsToNoExitAction() {
		val main = spyk(get<Main>())

		main.runExample(arrayOf("example", ExampleNames.MULTI_TRAIN_LOOP, SHORT_END_TIME))

		verify { main.runExampleContext(any(), any(), any(), null) }
	}

	@Test
	@DisplayName("runExampleContext with the default leaves the run harness without an exit action")
	fun runExampleContextLeavesNoExitAction() {
		val context = multiTrainLoopContext()

		get<Main>().runExampleContext(context, SHORT_END_TIME.toDouble(), ExampleNames.MULTI_TRAIN_LOOP)

		assertThat(context.runHarnessSettings.exitAction, name = "exit action").isNull()
	}

	@Test
	@DisplayName("a sim run the engine-liveness trigger ends calls the injected exit action with 3")
	fun simRunStallCallsTheExitActionWithThree() {
		val context = multiTrainLoopContext().tracked()
		val stuck = FaultInjectionProcessFixture.stuckAt(STALL_AT)
		context.setMainProcess(StallStartingMainProcess(stuck))
		val fakeNanos = AtomicLong(0L)
		context.runHarnessSettings =
			RunHarnessSettings(
				clock = { fakeNanos.get() },
				ticker = {
					delay(1L)
					if (stuck.stalled) fakeNanos.addAndGet(STEP_NANOS)
				}
			)
		val exits = CopyOnWriteArrayList<Int>()

		val outcome = get<Main>().runSimulationContext(context) { exits += it }

		assertThat(outcome).isEqualTo(RunOutcome.ENGINE_STALLED)
		assertThat(exits, name = "exit action calls").isNotEmpty()
		assertThat(exits.toSet(), name = "exit codes").isEqualTo(setOf(ENGINE_STALLED_EXIT_CODE))
	}

	private companion object {
		const val END_TIME = "600"
		const val SHORT_END_TIME = "30"
		const val STALL_AT = 5.0
		const val STEP_NANOS = 10_000_000_000L
	}
}
