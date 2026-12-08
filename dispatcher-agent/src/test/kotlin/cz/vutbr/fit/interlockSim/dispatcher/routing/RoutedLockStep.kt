/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481): lock-step pacing of a threaded routed run, so its outcome does not depend on machine speed.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.dispatcher.SnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Lock-step pacing of a threaded `shuntingLoop` run of the LLM arm's routed path. The production simulation never
 * waits for the dispatcher thread or the routing thread, so an unpaced run outruns them by an amount that depends on
 * the machine: on a slow or loaded CI runner the run can end before the first batch is drained. A test that asserts
 * on what the routed path carried out paces the run here instead, and stays on the real threads:
 *
 * - the simulation thread calls [step] at each control step, after its drain: it releases the dispatcher for one
 *   cycle on the tick it just published and waits until that cycle is over and every batch handed over so far was
 *   posted by the routing thread;
 * - the dispatcher thread calls [cycleDone] after each completed cycle;
 * - the planner is wrapped by [planner], which counts the cycles that hand a batch over, and the routing thread
 *   runs [hooks], which count the batches it posted.
 *
 * So a batch observed at tick O is translated on snapshot N = O and drained at the next control step, D = N + 1,
 * on every machine. The wait bound only keeps a broken run from hanging the build; it is never reached in a passing
 * run and nothing sleeps.
 */
class RoutedLockStep {
	private val lock = ReentrantLock()
	private val changed = lock.newCondition()
	private var handedBatches = 0L
	private var postedBatches = 0L
	private var completedCycles = 0L

	/** [inner], counting each cycle whose decisions hand a batch over (any decision but a `NoAction`). */
	fun planner(inner: DispatcherPlanner): DispatcherPlanner =
		object : DispatcherPlanner by inner {
			override suspend fun plan(observation: DispatchObservation): List<DispatchDecision> =
				inner.plan(observation).also { decisions ->
					if (decisions.any { it !is DispatchDecision.NoAction }) update { handedBatches++ }
				}
		}

	/** The routing-thread hooks: every batch the routing thread posts (or found empty) is counted. */
	val hooks: RoutingThreadHooks =
		object : RoutingThreadHooks {
			override fun afterPost(batch: LowLevelBatch) = update { postedBatches++ }
		}

	/** Dispatcher thread: one cycle is over. */
	fun cycleDone() = update { completedCycles++ }

	/**
	 * Simulation thread: releases the dispatcher for one cycle through [signal] and waits until that cycle is over
	 * and the routing thread has posted every batch handed over to it.
	 */
	fun step(signal: SnapshotSignal) {
		val cycle = lock.withLock { completedCycles + 1 }
		signal.signal()
		lock.withLock {
			while (completedCycles < cycle || postedBatches < handedBatches) {
				check(changed.await(WAIT_BOUND_SECONDS, TimeUnit.SECONDS)) {
					"No dispatcher cycle or routed batch for $WAIT_BOUND_SECONDS s"
				}
			}
		}
	}

	private fun update(change: () -> Unit) =
		lock.withLock {
			change()
			changed.signalAll()
		}

	private companion object {
		const val WAIT_BOUND_SECONDS = 30L
	}
}
