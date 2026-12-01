/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.11 (#1466): an over-budget entry probe ends the run as a process failure.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertFailure
import assertk.assertions.cause
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.SimulationProcessFactory
import cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.DefaultTopologyNavigator
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.RouteSearchBudgetExceededException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.pathfinding.DefaultAutomaticPathFindingService
import cz.vutbr.fit.interlockSim.pathfinding.DefaultRouteFinder
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import kotlin.test.Test

/**
 * The one production caller of the entry probe, the `pathFree` condition of [InOutWorker], meets an
 * over-budget route search: the probe throws (Issue #1466, owner ruling O8) and the run ends as a
 * process failure (Issue #1112). Before Issue #1466 the train waited at its InOut for the rest of
 * the run.
 *
 * Asserted here: the failure's cause is a [RouteSearchBudgetExceededException] and the recorded
 * `processFailure.exceptionType` names it. The end-cause JSON mapping in `RunRecordJsonWriter`
 * (`PROCESS_FAILED`) is the mechanism that consumes that record — part of the story this test rides
 * on, not asserted by it.
 *
 * The workers' reservation service runs over a navigator with a tiny node budget; the loop's own
 * entry reservation keeps the context's default budget, so the train is admitted and queued.
 */
class OverBudgetProbeRunEndTest : CommonKoinTestBase() {
	private companion object {
		/** No search from a vyhybna InOut completes within it: the start node alone uses it up. */
		const val TINY_BUDGET: Int = 1
		const val END_TIME: Long = 600L
	}

	/** The default main process, and InOut workers whose probes search with [TINY_BUDGET]. */
	private class TinyBudgetWorkers : SimulationProcessFactory {
		private val default = DefaultSimulationProcessFactory()

		override fun createMainProcess(env: SimulationEnvironment): LoopProcess = default.createMainProcess(env)

		override fun createInOutWorker(
			env: SimulationEnvironment,
			inOut: DynamicInOut
		): InOutWorker {
			val ctx = env as DefaultSimulationContext
			val navigator = DefaultTopologyNavigator(ctx, routeNodeBudget = TINY_BUDGET)
			val service =
				DefaultPathReservationService(
					navigator,
					ctx,
					ctx.scope.get(),
					ctx.scope.get(),
					DefaultRouteFinder(DefaultAutomaticPathFindingService(navigator))
				)
			return InOutWorker(env, inOut, navigator, service)
		}
	}

	@Test
	fun anOverBudgetEntryProbeEndsTheRunAsAProcessFailure() {
		val ctx = CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, TinyBudgetWorkers()).tracked()
		val (from, to) = ctx.getInOuts().toList()
		ctx.setMainProcess(
			MultiTrainLoop(
				ctx,
				endTime = END_TIME,
				trainSpecs = listOf(MultiTrainLoop.TrainSpec(inName = from.name, outName = to.name, inTime = 0.0))
			)
		)

		val thrown = assertFailure { ctx.run() }.isInstanceOf(ProcessFailedException::class)

		thrown.cause().isNotNull().isInstanceOf(RouteSearchBudgetExceededException::class)
		thrown
			.prop(ProcessFailedException::processFailure)
			.prop("exceptionType") { it.exceptionType }
			.isEqualTo("RouteSearchBudgetExceededException")
	}
}
