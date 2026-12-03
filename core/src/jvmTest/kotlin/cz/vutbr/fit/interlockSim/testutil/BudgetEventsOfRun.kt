/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * kDisco run harness for the route-search accounting events.
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Simulation
import cz.ksimulantenbande.kdisco.SimulationEvent
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import kotlinx.coroutines.runBlocking

/**
 * Runs [body] inside a kDisco process and returns the budget events it announced (the accounting
 * emit is a no-op outside a run, and one must not be claimed from a run that never happened). The
 * one shared home for the suite's budget-event observations — the kDisco event plumbing that used
 * to live as private copies in the route-search denial and foreign-finder fallback tests.
 */
fun budgetEventsOf(body: () -> Unit): List<RunAccountingEvent.RouteSearchBudgetExceeded> {
	val announced = mutableListOf<RunAccountingEvent.RouteSearchBudgetExceeded>()
	val caller =
		object : Process() {
			override suspend fun actions() = body()
		}
	runBlocking {
		val simulation = Simulation.create { Process.activate(caller) }
		simulation.onEvent { event ->
			val payload = (event as? SimulationEvent.Custom)?.payload
			if (payload is RunAccountingEvent.RouteSearchBudgetExceeded) announced += payload
		}
		simulation.run(1.0)
	}
	return announced
}
