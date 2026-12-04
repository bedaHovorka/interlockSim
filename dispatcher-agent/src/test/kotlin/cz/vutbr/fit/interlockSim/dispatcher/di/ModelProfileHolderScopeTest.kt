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
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.ModelProfileHolder
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.module.Module

/**
 * Verifies the per-context [ModelProfileHolder] binding in [dispatcherAgentModule] (Issue #1531):
 * one holder per run, never shared by two contexts, and empty until an LLM example starts its read.
 */
@DisplayName("ModelProfileHolder is scoped per simulation context (#1531)")
class ModelProfileHolderScopeTest : DispatcherKoinTestBase() {
	override fun getTestModules(): List<Module> = listOf(dispatcherAgentModule, commonCoreTestModule)

	private fun loadContext(): DefaultSimulationContext = TestFixtures.newShuntingSimulationContext().tracked()

	@Test
	@DisplayName("one context resolves the same holder every time")
	fun sameHolderWithinAContext() {
		val context = loadContext()

		assertThat(context.scope.get<ModelProfileHolder>()).isSameInstanceAs(context.scope.get<ModelProfileHolder>())
	}

	@Test
	@DisplayName("two contexts get independent holders")
	fun holdersAreNotShared() {
		val first = loadContext()
		val second = loadContext()

		assertThat(second.scope.get<ModelProfileHolder>()).isNotSameInstanceAs(first.scope.get<ModelProfileHolder>())
	}

	@Test
	@DisplayName("a fresh holder has no read and nothing to wait for")
	fun freshHolderIsEmpty() {
		val holder = loadContext().scope.get<ModelProfileHolder>()

		assertThat(holder.awaitBlocking()).isNull()
		assertThat(holder.isStarted).isFalse()
		assertThat(holder.isComplete).isTrue()
	}
}
