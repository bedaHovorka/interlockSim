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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.testutil.DispatcherThreads
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The headless mode of the dispatcher runtime (Issue #1585): `Main.runExample`'s run of an example starts the
 * context's dispatcher thread before the run and stops it after, so the driver cycled during the run and no
 * dispatcher thread outlives it. The lock-stepped console arm would wait at its first control step without it.
 */
@Tag("integration-test")
@DisplayName("Main.runExample starts and stops the example's dispatcher runtime (#1585)")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class MainRunExampleDispatcherRuntimeTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@Test
	fun `a headless example run drives its dispatcher thread and leaves none alive`() {
		val context =
			createExampleContextFromMap(
				get<ExampleRegistry>().examples,
				get<SimulationContextFactory>(),
				ExampleNames.SHUNTING_LOOP,
				END_TIME.toString()
			)
		val runtime = checkNotNull(context.scope.dispatcherRuntimeOrNull()) { "no dispatcher runtime published" }
		val driverLoop = checkNotNull(context.scope.agentDriverLoopOrNull()) { "no driver loop installed" }

		get<Main>().runExampleContext(context, END_TIME.toDouble(), ExampleNames.SHUNTING_LOOP)

		assertThat(driverLoop.cycleCount, name = "driver cycles during the run").isGreaterThan(0L)
		assertThat(runtime.isActive, name = "runtime flag after the run").isFalse()
		assertFailure { runtime.start() }.isInstanceOf(IllegalStateException::class)
		assertThat(DispatcherThreads.joinAll(GUARD_MILLIS), name = "dispatcher threads alive").isEmpty()
	}

	private companion object {
		const val END_TIME = 30L
		const val GUARD_MILLIS = 30_000L
	}
}
