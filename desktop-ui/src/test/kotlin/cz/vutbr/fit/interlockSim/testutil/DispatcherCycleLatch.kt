/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.agentDriverLoopOrNull
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.onRunEnded

/**
 * Latches a wired LLM run of the `:desktop-ui` examples to its dispatcher (Issue #1621), so its outcome does not
 * depend on machine speed. The production LLM arm never waits for the dispatcher; `RoutedLockStep` paces a
 * hand-wired routed run in `:dispatcher-agent` test sources, out of reach of an example built by `ExampleRegistry`.
 * This latch wraps the wired control step instead and changes no production code:
 *
 * 1. the wired step runs (it signals the dispatcher for the tick just published, then drains);
 * 2. the simulation thread waits until the dispatcher cycle of that tick has finished ([CycleTickHistory]);
 * 3. it waits until the driver has handed that cycle over (the driver loop started its next attempt) and the
 *    routing thread has posted every batch handed over (nothing outstanding on the routed pipeline).
 *
 * So each control step is one dispatcher cycle, and a batch observed at tick N is drained at the next control step
 * on every machine. The simulation is never faster than the dispatcher. The waits are conditions bounded only
 * against a broken run; nothing sleeps. At the step that ends the run the latch still waits for that step's cycle
 * (so the run JSON, written after the run, holds every cycle of the history), and at the run end it keeps the
 * perception snapshot of that last step as [endSnapshot].
 */
class DispatcherCycleLatch private constructor(
	private val loop: ShuntingLoop,
	private val history: CycleTickHistory,
	private val context: DefaultSimulationContext
) {
	/** The perception snapshot of the control step at which the run ended, `null` until then. */
	@Volatile
	var endSnapshot: SimulationSnapshot? = null
		private set

	private val pipeline: RoutedPipeline
		get() = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>()) { "not a routed LLM run" }

	private fun install() {
		val wired = checkNotNull(loop.controlStepListener) { "no wired control step" }
		loop.controlStepListener =
			ControlStepListener {
				val cycleIndex = history.size
				wired.onControlStep()
				val cycle = history.awaitCycle(cycleIndex)
				if (loop.isSimActive()) {
					awaitCondition("the cycle hand-over") { driverAttempt() > cycle.driverAttempt }
					awaitCondition("the routing thread") { routingQuiet() }
				}
			}
		// No control step runs after the step that wrote the end cause, so the latest perception snapshot at the
		// run end is the one of that step.
		val perception = context.scope.get<NetworkPerceptionPort>()
		context.onRunEnded { endSnapshot = perception.snapshot() }
	}

	private fun driverAttempt(): Long = context.scope.agentDriverLoopOrNull()?.cycleCount ?: 0L

	/** Every batch handed over is posted: the undrained cycles are only the posted batches (read in this order). */
	private fun routingQuiet(): Boolean {
		val undrained = pipeline.current.undrainedCycles()
		return undrained <= pipeline.queue.pendingBatches()
	}

	private fun awaitCondition(
		what: String,
		condition: () -> Boolean
	) {
		val deadline = System.nanoTime() + WAIT_BOUND_NANOS
		while (!condition()) {
			check(System.nanoTime() < deadline) { "No progress of $what within the latch bound" }
			Thread.yield()
		}
	}

	companion object {
		private const val WAIT_BOUND_NANOS = 30_000_000_000L

		/** Installs a latch on the LLM run of [context] (wired, not yet run), paced by [history]. */
		fun installOn(
			context: DefaultSimulationContext,
			history: CycleTickHistory
		): DispatcherCycleLatch =
			DispatcherCycleLatch(context.mainProcess as ShuntingLoop, history, context).also { it.install() }
	}
}
