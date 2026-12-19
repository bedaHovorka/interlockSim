/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1481, #1482): lock-step pacing of a threaded routed run, so its outcome does not depend on machine speed.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.dispatcher.SnapshotSignal
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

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
 * - the planner is wrapped by [planner], which counts the cycles that hand a batch over (returned decisions or
 *   actuator-tool emissions), and the routing thread runs [hooks], which count the batches it posted.
 *
 * So a batch observed at tick O is translated on snapshot N = O and drained at the next control step, D = N + 1,
 * on every machine.
 *
 * **Seeded delays (Issue #1482, test (b)).** With a [delaySeed], before it posts a batch translated at N the routing
 * thread holds it until the simulation has published tick N + m, m drawn from 0..K+1 by the seed. The simulation
 * thread calls [publish] at each control step before its drain: it releases the held batch whose tick has come and
 * waits until the routing thread is quiet again (every handed batch posted, or one held for a later tick). A batch
 * held for m ≥ 1 is therefore drained at exactly D = N + m, so m = K + 1 is refused `STALE_SNAPSHOT` on every
 * machine, and the seed alone decides the whole run.
 *
 * The wait bound only keeps a broken run from hanging the build; it is never reached in a passing run, and nothing
 * sleeps.
 *
 * @param delaySeed the seed of the routing-thread delays, or `null` for none
 * @param waitBoundSeconds the wait bound; a run with a live model (Issue #1630, the V2 trial runner) needs a cycle
 *   of a live model to fit in it
 */
class RoutedLockStep(
	delaySeed: Long? = null,
	private val waitBoundSeconds: Long = WAIT_BOUND_SECONDS
) {
	private val delays = delaySeed?.let(::Random)
	private val lock = ReentrantLock()
	private val changed = lock.newCondition()
	private var handedBatches = 0L
	private var postedBatches = 0L
	private var completedCycles = 0L
	private var publishedTick = 0L
	private var heldUntil: Long? = null
	private var ended = false

	/**
	 * [inner], counting each cycle that hands a batch over: its returned decisions hold one that is not a
	 * `NoAction`, or its actuator tools posted an action to the hand-off during the cycle ([toolActions] after
	 * `plan()` returns, e.g. `SinkHolder.actionsThisCycle`; the tool-emitted actions and the returned decisions go
	 * over as one batch). Counted on the dispatcher thread before the hand-over, so the simulation thread waits in
	 * [step] until the routing thread has posted that batch, also when every action of the cycle was tool-emitted.
	 */
	fun planner(
		inner: DispatcherPlanner,
		toolActions: () -> Int = { 0 }
	): DispatcherPlanner =
		object : DispatcherPlanner by inner {
			override suspend fun plan(observation: DispatchObservation): List<DispatchDecision> =
				inner.plan(observation).also { decisions ->
					val handsOver = decisions.any { it !is DispatchDecision.NoAction } || toolActions() > 0
					if (handsOver) update { handedBatches++ }
				}
		}

	/**
	 * The routing-thread hooks: a batch is held by its seeded delay before it is posted, and every batch the routing
	 * thread posts (or found empty) is counted.
	 */
	val hooks: RoutingThreadHooks =
		object : RoutingThreadHooks {
			override fun beforePost(batch: LowLevelBatch) {
				delays?.let { holdUntil(batch.snapshotTick + it.nextInt(LowLevelDrain.STALENESS_BOUND_STEPS + 2)) }
			}

			override fun afterPost(batch: LowLevelBatch) = update { postedBatches++ }
		}

	/** Dispatcher thread: one cycle is over. */
	fun cycleDone() = update { completedCycles++ }

	/**
	 * Simulation thread, before the drain of [tick]: releases a batch held until [tick] and waits until the routing
	 * thread is quiet.
	 */
	fun publish(tick: Long) {
		update { publishedTick = tick }
		awaitUntil { routingQuiet() }
	}

	/**
	 * Simulation thread, after the drain: releases the dispatcher for one cycle through [signal] and waits until that
	 * cycle is over and the routing thread is quiet: every batch handed over to it posted, or one held for a later
	 * tick.
	 */
	fun step(signal: SnapshotSignal) {
		val cycle = lock.withLock { completedCycles + 1 }
		signal.signal()
		awaitUntil { completedCycles >= cycle && routingQuiet() }
	}

	/** Test thread, once the run has ended: nothing is held any longer. */
	fun end() = update { ended = true }

	private fun routingQuiet(): Boolean = postedBatches >= handedBatches || (heldUntil ?: 0L) > publishedTick

	/** Routing thread: holds the batch in hand until tick [target] is published or the run has ended. */
	private fun holdUntil(target: Long) =
		lock.withLock {
			heldUntil = target
			changed.signalAll()
			try {
				while (publishedTick < target && !ended) awaitChange()
			} finally {
				heldUntil = null
			}
		}

	private fun awaitUntil(condition: () -> Boolean) =
		lock.withLock {
			while (!condition()) awaitChange()
		}

	private fun awaitChange() {
		check(changed.await(waitBoundSeconds, TimeUnit.SECONDS)) {
			"No dispatcher cycle, routed batch or published tick for $waitBoundSeconds s"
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
