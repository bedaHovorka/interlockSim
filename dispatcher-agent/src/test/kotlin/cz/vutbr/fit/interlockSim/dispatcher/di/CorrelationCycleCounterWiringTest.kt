/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1620): the correlation-cycle clock of a context.
 */
package cz.vutbr.fit.interlockSim.dispatcher.di

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotSameInstanceAs
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CorrelationCycleCounter
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadShuntingLoopContext
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import org.junit.jupiter.api.Test
import org.koin.core.module.Module

/**
 * The correlation-cycle clock moved out of `ActuatorCommandQueue` (Issue #1620): one [CorrelationCycleCounter] per
 * context, owned by the context's [DispatcherRuntime] and bound `scoped`. The context's [CommandCorrelationMap] and its
 * [RoutingHandOff] stamp the counter's current cycle, so an advance is seen by both, as the queue's advance was.
 */
class CorrelationCycleCounterWiringTest : DispatcherKoinTestBase() {
	override fun getTestModules(): List<Module> = listOf(dispatcherAgentModule, commonCoreTestModule)

	@Test
	fun `the context's counter is its dispatcher runtime's and is not shared with another context`() {
		loadShuntingLoopContext().use { first ->
			loadShuntingLoopContext().use { second ->
				val counter = first.scope.get<CorrelationCycleCounter>()

				assertThat(counter).isSameInstanceAs(first.scope.get<DispatcherRuntime>().correlationCycles)
				assertThat(counter).isSameInstanceAs(first.scope.get<CorrelationCycleCounter>())
				assertThat(counter).isNotSameInstanceAs(second.scope.get<CorrelationCycleCounter>())
			}
		}
	}

	@Test
	fun `the correlation map and the routing hand-off stamp the counter's current cycle`() {
		loadShuntingLoopContext().use { context ->
			val counter = context.scope.get<CorrelationCycleCounter>()
			val map = context.scope.get<CommandCorrelationMap>()
			val handOff = context.scope.get<RoutingHandOff>()
			val decision = HighLevelCommand.ApproveTrain("T1")

			counter.advance()
			counter.advance()
			map.register(listOf(decision), ActionAuthor.LLM)
			val batch = handOff.handOverCycle(OBSERVED_TICK, listOf(decision), ActionAuthor.LLM, reason = "")

			assertThat(map.correlate(decision)?.tickIndex, name = "map tick index").isEqualTo(2L)
			assertThat(
				batch
					?.entries
					?.single()
					?.correlation
					?.tickIndex,
				name = "hand-off tick index"
			).isEqualTo(2L)
		}
	}

	private companion object {
		const val OBSERVED_TICK = 7L
	}
}
