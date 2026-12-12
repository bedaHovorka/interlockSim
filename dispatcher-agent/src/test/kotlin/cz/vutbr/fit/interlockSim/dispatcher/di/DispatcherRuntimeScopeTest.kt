/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.di

import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import kotlinx.coroutines.awaitCancellation
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The [DispatcherRuntime] binding in [dispatcherAgentModule] (Issue #1585): `scoped` per simulation context, never
 * `single` (#1317), and stopped by the scope's close as a backstop.
 */
@DisplayName("DispatcherRuntime is scoped per simulation context and stopped by its close (#1585)")
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class DispatcherRuntimeScopeTest : DispatcherKoinTestBase() {
	override fun getTestModules(): List<Module> = listOf(dispatcherAgentModule, commonCoreTestModule)

	private fun loadContext(): DefaultSimulationContext = TestFixtures.newShuntingSimulationContext().tracked()

	@Test
	@DisplayName("two contexts get independent runtimes")
	fun runtimesAreNotShared() {
		val first = loadContext()
		val second = loadContext()

		assertThat(second.scope.get<DispatcherRuntime>()).isNotSameInstanceAs(first.scope.get<DispatcherRuntime>())
	}

	@Test
	@DisplayName("closing the context stops a runtime that is still running")
	fun closingTheContextStopsTheRuntime() {
		val context = loadContext()
		val runtime = context.scope.get<DispatcherRuntime>()
		val running = CountDownLatch(1)
		val ended = CountDownLatch(1)
		runtime.install {
			try {
				running.countDown()
				awaitCancellation()
			} finally {
				ended.countDown()
			}
		}
		runtime.start()
		check(running.await(GUARD_SECONDS, TimeUnit.SECONDS)) { "driver never ran" }

		context.close()

		assertThat(runtime.isActive, name = "runtime flag after close").isFalse()
		assertThat(ended.await(GUARD_SECONDS, TimeUnit.SECONDS), name = "driver ended").isTrue()
	}

	private companion object {
		const val GUARD_SECONDS = 10L
	}
}
