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
import cz.vutbr.fit.interlockSim.dispatcher.agents.SkippedTrainsNote
import cz.vutbr.fit.interlockSim.dispatcher.planner.MeasuringPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickRecord
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The per-cycle tick history of one LLM run (Issue #1621): the reader of the [TickRecord] of every dispatcher
 * cycle, in cycle order, from the run's own `KoogAgentPlanAdapter`. The run JSON holds only per-run counts
 * (`silentCyclesByCause`); this history holds each cycle's outcome and `TimeoutNoOpCause`, so a test can say which
 * cycle ended how. Test sources only.
 *
 * Each [Cycle] also keeps the tick its snapshot was observed at (the tick the low-level stamps call O) and the
 * driver loop's attempt count while it ran, which [DispatcherCycleLatch] uses to know when the cycle is handed over.
 * Attach it before the run ([attachTo]); its listener runs on the dispatcher thread.
 */
class CycleTickHistory private constructor(
	private val loop: ShuntingLoop,
	private val driverAttempt: () -> Long
) {
	/** One finished cycle: its 0-based [index], its [record], its observed tick and the driver attempt it ran in. */
	data class Cycle(
		val index: Int,
		val record: TickRecord,
		val observedTick: Long,
		val driverAttempt: Long
	) {
		/** The silent-cycle cause of the cycle, `null` for a cycle that gave a command. */
		val silentCause: SilentCycleCause? get() = SilentCycleCause.of(record.outcome, record.timeoutNoOpCause)
	}

	private val lock = ReentrantLock()
	private val changed = lock.newCondition()
	private val recorded = mutableListOf<Cycle>()

	/** The number of cycles finished so far. */
	val size: Int get() = lock.withLock { recorded.size }

	/** Every cycle finished so far, in order. */
	fun cycles(): List<Cycle> = lock.withLock { recorded.toList() }

	/** Waits (bounded only against a broken run) until cycle [index] has finished, and returns it. */
	fun awaitCycle(index: Int): Cycle =
		lock.withLock {
			while (recorded.size <= index) {
				check(changed.await(WAIT_BOUND_SECONDS, TimeUnit.SECONDS)) {
					"Dispatcher cycle $index did not finish within $WAIT_BOUND_SECONDS s"
				}
			}
			recorded[index]
		}

	/** The silent cycles per cause name, counted from the history, zero counts left out. */
	fun silentCyclesByCause(): Map<String, Long> =
		cycles()
			.mapNotNull { it.silentCause?.name }
			.groupingBy { it }
			.eachCount()
			.mapValues { it.value.toLong() }

	/**
	 * The skipped-trains note (#1413) as the cycle message after each cycle renders it: element `i` is the note block
	 * after cycle `i`, replayed from the history by the note's own rules (a cycle that showed no message, an
	 * open-breaker skip, keeps the trains of the last message).
	 */
	fun skippedTrainsNotes(): List<String> {
		val note = SkippedTrainsNote()
		return cycles().map { cycle ->
			val record = cycle.record
			val skipped =
				when {
					record.nextSectionOffers != null -> record.nextSectionOffers?.skippedTrainIds
					record.nextSectionOffersFailed -> emptySet()
					else -> null
				}
			note.recordCycle(skipped, silent = SilentCycleCause.isSilent(record.outcome))
			note.renderPromptBlock()
		}
	}

	private fun record(tick: TickRecord) {
		lock.withLock {
			recorded += Cycle(recorded.size, tick, loop.latestDispatchLoopSnapshot().tick, driverAttempt())
			changed.signalAll()
		}
	}

	companion object {
		private const val WAIT_BOUND_SECONDS = 30L

		/** Attaches a history to the LLM run of [context] (wired, not yet run). */
		fun attachTo(context: DefaultSimulationContext): CycleTickHistory {
			val loop = context.mainProcess as ShuntingLoop
			val scope = context.scope
			val history = CycleTickHistory(loop) { scope.agentDriverLoopOrNull()?.cycleCount ?: 0L }
			checkNotNull(scope.publishedOrNull<MeasuringPlanAdapter>()) { "not an LLM run" }
				.inner
				.addTickListener { history.record(it) }
			return history
		}
	}
}
