/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActObservers
import cz.vutbr.fit.interlockSim.context.navigation.ExpiryActRow
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ScriptedQueueRun
import cz.vutbr.fit.interlockSim.dispatcher.testutil.wireScriptedThroughQueue
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * On a whole scripted run the observers see exactly the acts the run JSON counts (Issue #1622, ruling F1 required
 * test 3): per counted-automatic row, the observer calls equal the `countedAutomatics` row of the frozen snapshot.
 */
@DisplayName("The act observers see every counted act of a run (Issue #1622)")
class CountedActObserverEqualityTest : DispatcherKoinTestBase() {
	private fun ofExpiry(row: ExpiryActRow): CountedAutomatic =
		when (row) {
			ExpiryActRow.WHOLE_HOLDING -> CountedAutomatic.EXPIRY_WHOLE_HOLDING
			ExpiryActRow.OCCUPYING_TAIL -> CountedAutomatic.EXPIRY_OCCUPYING_TAIL
			ExpiryActRow.ON_REQUEST -> CountedAutomatic.EXPIRY_ON_REQUEST
		}

	/** A shuntingLoop context with a route planted for a train that never exists. */
	private fun plantedContext(): DefaultSimulationContext {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		val inOuts = context.getInOuts()
		val planted =
			context.getRoutingServices().getPathReservationService().reservePath(
				"Phantom",
				context.toDynamic(inOuts.single { it.name == "A" }),
				context.toDynamic(inOuts.single { it.name == "B" })
			)
		assertThat(planted).isInstanceOf(PathReservationService.ReservationResult.Success::class)
		return context
	}

	/** Runs [context] with both observers installed before the run; returns the run and the observed rows. */
	private fun observedRun(
		context: DefaultSimulationContext,
		wireSweeper: Boolean
	): Pair<ScriptedQueueRun, Map<String, Long>> {
		val observed = mutableMapOf<String, Long>()

		fun count(row: CountedAutomatic) {
			observed[row.name] = (observed[row.name] ?: 0L) + 1L
		}
		context.scope.get<ExpiryActObservers>().install { _, row, _ -> count(ofExpiry(row)) }
		val wiring =
			wireScriptedThroughQueue(
				context = context,
				planner = ScriptedPlanner.silent("observer-equality"),
				endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME,
				wireSweeper = wireSweeper
			)
		wiring.sweeper?.actObservers?.install { _, row, _ -> count(row) }
		return wiring.run() to observed
	}

	private fun assertEqualRows(
		run: ScriptedQueueRun,
		observed: Map<String, Long>
	) {
		val counted = assertThat(run.snapshot.countedAutomatics).isNotNull()
		val sweepAndExpiryRows =
			CountedAutomatic.entries.filter {
				it.name.startsWith(
					"EXPIRY"
				) ||
					it.name.startsWith("SWEEP")
			}
		counted
			.transform { rows -> sweepAndExpiryRows.associate { it.name to (rows[it.name] ?: 0L) } }
			.isEqualTo(sweepAndExpiryRows.associate { it.name to (observed[it.name] ?: 0L) })
	}

	@Test
	fun `the expiry observer sees the C1 act the run counts`() {
		val (run, observed) = observedRun(plantedContext(), wireSweeper = false)

		assertThat(observed[CountedAutomatic.EXPIRY_WHOLE_HOLDING.name]).isEqualTo(1L)
		assertEqualRows(run, observed)
	}

	@Test
	fun `the sweep observer sees the C6 act the run counts`() {
		val (run, observed) = observedRun(plantedContext(), wireSweeper = true)

		assertThat(observed[CountedAutomatic.SWEEP_PHANTOM.name]).isEqualTo(1L)
		assertEqualRows(run, observed)
	}
}
