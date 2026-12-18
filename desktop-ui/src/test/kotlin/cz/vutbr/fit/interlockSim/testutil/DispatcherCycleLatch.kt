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
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedPipeline
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Latches a wired LLM run of the `:desktop-ui` examples to its dispatcher (Issue #1621), so its outcome does not
 * depend on machine speed. The production LLM arm never waits for the dispatcher; `RoutedLockStep` paces a
 * hand-wired routed run in `:dispatcher-agent` test sources, out of reach of an example built by `ExampleRegistry`.
 * This latch wraps the wired control step instead and changes no production code:
 *
 * 1. the wired step runs: it signals the dispatcher for the tick just published, then drains the low-level queue;
 * 2. the step is marked drained, which opens [awaitDrainOf] for its cycle;
 * 3. the simulation thread waits until the dispatcher cycle of that tick has finished ([CycleTickHistory]);
 * 4. it waits until the driver has handed that cycle over (the driver loop started its next attempt) and the
 *    routing thread has posted every batch handed over (nothing outstanding on the routed pipeline).
 *
 * The wired step signals the dispatcher **before** its drain, so the control step alone cannot keep a fast
 * dispatcher (a loopback mock answers in a few milliseconds) from posting its batch before that same drain when
 * the simulation thread is descheduled between the signal and the drain. The model side closes that gap: the test
 * holds each chat request of a cycle in [awaitDrainOf] (from `MockOllamaServer.onChatRequest`) until step 2 of the
 * cycle's own control step. A cycle that sends no chat request (an open-breaker skip, or a cycle with no message)
 * gives no command and needs no gate. So a batch observed at tick N is drained at the next control step, never at
 * N. The waits are conditions bounded only against a broken run (the polled ones park with a short back-off); no
 * fixed sleep decides an outcome. At the step that ends the run the latch still waits for that step's cycle (so
 * the run JSON, written after the run, holds every cycle of the history), and then captures a fresh perception
 * snapshot on the simulation thread as [endSnapshot]: the state after that step's drain and sweep, at the step at
 * which the end cause is written. (The published snapshot is older: it is the one the step's dispatcher cycle
 * observed, from before the drain.)
 *
 * The latch also keeps the skipped-trains note of #1413 as the run itself renders it
 * ([CycleHistory.skippedTrainsNote], the instance the next cycle message reads), after the hand-over of each cycle
 * ([notesAfterCycles]); the note of the cycle of the run-ending step, which the latch does not wait to see handed
 * over, is read by [recordRemainingNotes] once the dispatcher thread is joined.
 */
class DispatcherCycleLatch private constructor(
	private val loop: ShuntingLoop,
	private val history: CycleTickHistory,
	private val context: DefaultSimulationContext
) {
	/** The perception snapshot captured at the end of the control step that ended the run, `null` until then. */
	@Volatile
	var endSnapshot: SimulationSnapshot? = null
		private set

	/**
	 * The skipped-trains note after each cycle, in cycle order: element `i` is the note block the run rendered after
	 * cycle `i` was handed over, the block the cycle message of cycle `i + 1` carries.
	 */
	val notesAfterCycles: List<String> get() = notes.toList()

	/** How many [awaitDrainOf] waits ran out of their bound; a sound run has none. */
	val drainGateTimeouts: Int get() = gateTimeouts.get()

	private val gateLock = ReentrantLock()
	private val drained = gateLock.newCondition()
	private var drainedSteps = 0
	private var runEnded = false
	private val gateTimeouts = AtomicInteger()
	private val cycleHistory = context.scope.get<CycleHistory>()
	private val notes = CopyOnWriteArrayList<String>()

	private val perception = context.scope.get<NetworkPerceptionPort>()

	private val pipeline: RoutedPipeline
		get() = checkNotNull(context.scope.publishedOrNull<RoutedPipeline>()) { "not a routed LLM run" }

	private fun install() {
		val wired = checkNotNull(loop.controlStepListener) { "no wired control step" }
		loop.controlStepListener =
			ControlStepListener {
				val cycleIndex = history.size
				wired.onControlStep()
				markDrained(cycleIndex + 1)
				val cycle = history.awaitCycle(cycleIndex)
				if (loop.isSimActive()) {
					awaitCondition("the cycle hand-over") { driverAttempt() > cycle.driverAttempt }
					awaitCondition("the routing thread") { routingQuiet() }
					// Handed over: the adapter has recorded the cycle into the note (after its tick listener ran).
					check(notes.size == cycle.index) { "Note of cycle ${cycle.index} recorded out of order" }
					notes += cycleHistory.skippedTrainsNote.renderPromptBlock()
				} else {
					// The step ended the run: its cycle has finished, so a fresh capture changes no observation.
					endSnapshot = perception.captureSnapshot()
				}
			}
		context.onRunEnded {
			gateLock.withLock {
				runEnded = true
				drained.signalAll()
			}
		}
	}

	/**
	 * Holds the calling (model) thread until the control step of cycle [cycleIndex] has drained, or the run has
	 * ended. Returns `false`, and counts it in [drainGateTimeouts], only when the bound against a broken run ran out.
	 */
	fun awaitDrainOf(cycleIndex: Int): Boolean =
		gateLock.withLock {
			var remaining = WAIT_BOUND_NANOS
			while (drainedSteps <= cycleIndex && !runEnded) {
				if (remaining <= 0L) {
					gateTimeouts.incrementAndGet()
					return@withLock false
				}
				remaining = drained.awaitNanos(remaining)
			}
			true
		}

	/**
	 * Records the note after the last cycle, whose hand-over no control step waited for. Call it after the run, once
	 * the dispatcher thread is joined; only that one cycle may be missing.
	 */
	fun recordRemainingNotes() {
		val missing = history.size - notes.size
		check(missing in 0..1) { "$missing cycles have no recorded note; only the run-ending one may" }
		if (missing == 1) notes += cycleHistory.skippedTrainsNote.renderPromptBlock()
	}

	private fun markDrained(steps: Int) {
		gateLock.withLock {
			drainedSteps = steps
			drained.signalAll()
		}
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
		var pause = MIN_PAUSE_NANOS
		while (!condition()) {
			check(System.nanoTime() < deadline) { "No progress of $what within the latch bound" }
			LockSupport.parkNanos(pause)
			pause = minOf(pause * 2, MAX_PAUSE_NANOS)
		}
	}

	companion object {
		private const val WAIT_BOUND_NANOS = 30_000_000_000L

		/** The first and the longest pause of a polled wait: a short back-off, not a sleep the outcome depends on. */
		private const val MIN_PAUSE_NANOS = 10_000L
		private const val MAX_PAUSE_NANOS = 1_000_000L

		/** Installs a latch on the LLM run of [context] (wired, not yet run), paced by [history]. */
		fun installOn(
			context: DefaultSimulationContext,
			history: CycleTickHistory
		): DispatcherCycleLatch =
			DispatcherCycleLatch(context.mainProcess as ShuntingLoop, history, context).also { it.install() }
	}
}
