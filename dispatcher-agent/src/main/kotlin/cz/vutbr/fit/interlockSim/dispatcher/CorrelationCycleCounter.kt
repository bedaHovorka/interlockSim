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

import java.util.concurrent.atomic.AtomicLong

/**
 * The correlation-cycle clock of one simulation context: the dispatch cycle a command handed over now is stamped with
 * (its `tickIndex`, [CommandCorrelationMap.CommandAndTick.tickIndex]).
 *
 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] advances it once before each LLM cycle (and on
 * a circuit-breaker skip); the context's [CommandCorrelationMap], its
 * [cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff] and the rejection records of
 * [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory] read the current cycle. It starts at 0.
 *
 * Owned by the context's [DispatcherRuntime] ([DispatcherRuntime.correlationCycles]) and bound `scoped` to it in
 * `dispatcherAgentModule`, never `single`. Before Issue #1620 the clock was the cycle counter of the map behind
 * `ActuatorCommandQueue`, which the LLM arm kept only to read and advance it; the values are unchanged.
 *
 * Thread-safe: the dispatcher thread advances and reads it, the routing thread never touches it.
 *
 * @since Issue #1620 (Goal 9B SP6.6)
 */
class CorrelationCycleCounter {
	private val cycles = AtomicLong(0L)

	/** Starts the next dispatch cycle: commands handed over from now on get a tick index one higher. */
	fun advance() {
		cycles.incrementAndGet()
	}

	/** The dispatch cycle commands handed over now are stamped with. */
	fun current(): Long = cycles.get()
}
