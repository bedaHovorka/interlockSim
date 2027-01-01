/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Issues #1675 and #1976: a normal wait is not a stall.
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS

/**
 * The read-only port that `Train.waitForPathOrReportStall` asks whether its wait is normal (Issues #1675, #1976).
 *
 * A wait is **normal** while some chain of trains ahead leads to a train that moves on without help
 * ([WaitForGraph.backedWaiters]): such a wait has no upper limit. The run stops at a **standstill**: no such chain for
 * [StandstillClock.STANDSTILL_SECONDS] without a break, and never before
 * [OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS] of waiting. The support is sampled every
 * [StandstillClock.ASK_EVERY_SECONDS] and asked once more before a stop, so a shorter support can be missed. A free
 * route that nobody sets is no support. A train with no port (a run without a dispatcher;
 * `MultiTrainLoop` trains never ask this port) keeps the
 * 180 s stop of Issue #943.
 *
 * Simulation thread only. It is asked inside a wait condition, so it must schedule, activate and terminate nothing.
 */
internal interface StallDeferral {
	/** Who waits for whom now, built from the live state. */
	fun picture(): WaitPicture

	/** `true` for the first caller of the run: the one WARN about a long normal wait is written once per run. */
	fun claimLongWaitWarning(): Boolean

	companion object {
		/** Below this speed (m/s) a train does not count as moving, so a creeping train cannot back a wait for ever. */
		const val MOVING_ABOVE_MPS: Double = 0.01

		/**
		 * Whether a train progresses on its own (Issue #1675, traffic-simulation-expert ruling): it needs nothing
		 * from another train or from the dispatcher to move on. That is a running train (no [stand] mark and
		 * [moving]) or a train in its planned or commanded dwell ([dwelling]). A train that stands
		 * without a mark (a stop no [FrontStand] names, such as a mid-block standstill, or an approved train still
		 * waiting for its entry) does not progress (kotlin-tech-lead review of #1680). A [held] train progresses while
		 * it runs; once it stands, also in a dwell, its hold decides instead ([LoopStallDeferral];
		 * railway-civil-engineer, #1976). Never a [terminated] one.
		 */
		fun progresses(
			stand: FrontStand?,
			moving: Boolean,
			dwelling: Boolean,
			held: Boolean,
			terminated: Boolean
		): Boolean = !terminated && ((stand == null && moving) || (dwelling && !held))
	}
}

/**
 * Why a train's front stands for another train or for the dispatcher (Issue #1675); a train in none of these states,
 * and not in a dwell, runs. `Train` sets it only for its front, around the waits named here.
 */
internal enum class FrontStand {
	/** In `Train.waitForPathOrReportStall`: waits for its route to be reserved or extended. */
	PATH_WAIT,

	/** In a no-usable-path retry (`holdOrStopAfterNoUsablePath`, `holdOrStopAtOriginWithoutPath`). */
	NO_PATH_RETRY,

	/** Stands at or short of a restrictive signal, waiting for its aspect. */
	SIGNAL
}

/**
 * Who waits for whom at one instant (Issue #1976).
 *
 * @property progressing the trains that move on without help: running, in a station stop, held until a known time
 * @property backed each waiter in a normal wait, with one progressing train at the end of its chain
 * @property freeRoute the waiters with a route that could be set now, so that only a command is missing
 * @property atStop the trains with a route set that stand at a signal at STOP: only the dispatcher clears it
 * @property waiters every train that waits for another train, in train order
 */
internal class WaitPicture(
	val progressing: Set<String>,
	val backed: Map<String, String>,
	private val freeRoute: Set<String>,
	private val atStop: Set<String>,
	private val waiters: Set<String>,
	private val graph: WaitForGraph
) {
	/** Whether [train] stands for a good reason and no command could move it on now. */
	fun waitsNormally(train: String): Boolean = train in progressing || (train in backed && train !in freeRoute)

	/** What is known about the wait of [train]. */
	fun verdictOf(train: String): StallVerdict {
		val backer = backed[train]
		if (backer != null) return StallVerdict(backer, cycle = null)
		val ahead = graph.reachableFrom(train)
		// A train with a free route is no part of a deadlock: a command resolves it.
		val stuck = waiters.filterTo(linkedSetOf()) { it !in backed && it !in freeRoute }
		return StallVerdict(
			backedBy = null,
			cycle = graph.findCycle(within = stuck, from = train),
			routeFree = train in freeRoute,
			signalTrain = ahead.firstOrNull { it in atStop },
			freeRouteTrain = ahead.firstOrNull { it in freeRoute }
		)
	}
}

/**
 * The answer about one wait (Issues #1675, #1976).
 *
 * @property backedBy a progressing train at the end of the wait's backing chain; `null` when the wait is not backed
 * @property cycle a wait-for cycle that the train is part of or waits behind, in wait order; `null` when none is known
 * @property routeFree whether a route of the train is free and only nobody sets it
 * @property signalTrain a train ahead that stands at a signal at STOP with its route set; `null` when there is none
 * @property freeRouteTrain a train ahead whose route is free and only nobody sets it; `null` when there is none
 */
internal data class StallVerdict(
	val backedBy: String?,
	val cycle: List<String>?,
	val routeFree: Boolean = false,
	val signalTrain: String? = null,
	val freeRouteTrain: String? = null
) {
	/** What holds the trains ahead, as sentences for the log; `null` when nothing is known. */
	fun causeAhead(): String? =
		listOfNotNull(
			cycle?.let { "These trains wait for each other: ${it.joinToString()}." },
			freeRouteTrain?.let { "$it ahead has a free route, but it is not set." },
			signalTrain?.let { "$it ahead stands at a signal at STOP with its route set." }
		).joinToString(" ").ifEmpty { null }
}

/**
 * When an unbroken wait becomes a standstill (Issue #1976). It holds the one fact the rule needs beside the clock: the
 * last time the wait was backed. One per train front; [reset] with the rest of the wait bookkeeping.
 */
internal class StandstillClock {
	private var lastBackedAt: Double? = null
	private var lastAskedAt: Double? = null

	/** Starts over for a new wait. */
	fun reset() {
		lastBackedAt = null
		lastAskedAt = null
	}

	/** Notes that the wait is backed at [now]. */
	fun noteBacked(now: Double) {
		lastBackedAt = now
	}

	/**
	 * Whether the wait that began at [start] is a standstill at [now]. [isBacked] is asked only from
	 * [ASK_FROM_SECONDS] on: an earlier support cannot change the answer, so a shorter wait costs nothing.
	 *
	 * The condition of a wait is tested after every event and integration step, and one answer reads every train of the
	 * loop. So [isBacked] is asked once in [ASK_EVERY_SECONDS], and always before the answer becomes `true`. A support
	 * shorter than that can be missed; a run never stops while the wait is backed.
	 */
	fun isStandstill(
		start: Double,
		now: Double,
		isBacked: () -> Boolean
	): Boolean {
		val waited = now - start
		if (waited < ASK_FROM_SECONDS) return false
		val due =
			waited >= OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS &&
				(lastBackedAt?.let { now - it >= STANDSTILL_SECONDS } ?: true)
		if (!due && lastAskedAt?.let { now - it < ASK_EVERY_SECONDS } == true) return false
		lastAskedAt = now
		if (!isBacked()) return due
		noteBacked(now)
		return false
	}

	companion object {
		/** How long no train ahead may be able to clear a route before the run stops. */
		const val STANDSTILL_SECONDS: Double = 60.0

		/** The wait length from which support is observed. */
		const val ASK_FROM_SECONDS: Double = OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS - STANDSTILL_SECONDS

		/** How often support is observed: the length of one control step. */
		const val ASK_EVERY_SECONDS: Double = 2.0

		/** A normal wait of this length gets one WARN per run; the run goes on. */
		const val LONG_WAIT_SECONDS: Double = 600.0
	}
}

/**
 * Why a wait ended the run (Issue #1976): the `getObject()` of the [cz.vutbr.fit.interlockSim.exceptions.SimulationException]
 * that stops it. The exception message stays short; a window can say more from here.
 *
 * @property train the train that waited
 * @property place the name of the signal or entry it waited at
 * @property waitedSeconds how long it waited, in whole simulated seconds
 * @property atEntry whether it still stood outside, at its entry
 * @property cycle trains that wait for each other, in wait order; `null` when none is known
 * @property routeFree whether a route was free and only nobody set it
 * @property signalTrain a train ahead that stood at a signal at STOP with its route set; `null` when none is known
 * @property freeRouteTrain a train ahead whose route was free and only nobody set it; `null` when none is known
 */
data class StandstillDetails(
	val train: String,
	val place: String,
	val waitedSeconds: Int,
	val atEntry: Boolean,
	val cycle: List<String>? = null,
	val routeFree: Boolean = false,
	val signalTrain: String? = null,
	val freeRouteTrain: String? = null
)
