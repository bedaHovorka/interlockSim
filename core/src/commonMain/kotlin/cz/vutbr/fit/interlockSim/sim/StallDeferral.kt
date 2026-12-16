/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.11 (Issue #1675): the backed-wait deferral of the 180 s stall stop.
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS
import cz.vutbr.fit.interlockSim.sim.Train.Companion.OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS

/**
 * The read-only port that `Train.waitForPathOrReportStall` asks at the 180 s stall horizon and at each 60 s re-check
 * (Issue #1675, owner decision O4): whether the train's wait is backed now, and the hard bound of the run.
 *
 * A wait is backed when some chain of trains ahead leads to a train that progresses on its own
 * ([WaitForGraph.backedWaiters]); a backed wait is not stopped at 180 s but re-checked every
 * [OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS], up to [hardBoundSeconds] from the start of the wait. A train with no
 * provider (every run without a planned dwell) keeps the 180 s stop of Issue #943 byte for byte.
 *
 * Read only, simulation thread only, and asked only at the horizon instants, never in a wait condition.
 */
internal interface StallDeferral {
	/** The hard bound of a deferred wait, in seconds from the start of the wait ([hardBoundFor]). */
	val hardBoundSeconds: Double

	/** Whether the wait of [trainName] is backed now, and by which progressing train. */
	fun verdict(trainName: String): StallVerdict

	companion object {
		/**
		 * The hard bound of a deferred wait (Issue #1675): [OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS] plus the longest
		 * planned dwell of the run's train list. A blocker that has just started the longest dwell is ready at most
		 * one longest dwell later, and the 180 s cover its run-out and release. Strictly below
		 * [IdleWorkWatchdog.boundFor] whenever the dwell term is positive (180 s <
		 * [IdleWorkWatchdog.RUNNING_TIME_ALLOWANCE_SECONDS]), so a stuck wait still ends by its own error stop first.
		 */
		fun hardBoundFor(longestPlannedDwellSeconds: Double): Double =
			OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS + longestPlannedDwellSeconds

		/**
		 * Whether a train progresses on its own (Issue #1675, traffic-simulation-expert ruling): it needs nothing
		 * from another train or from the dispatcher to move on. That is a train in its planned or commanded dwell
		 * ([dwelling]) or a running train: no [stand] mark and [moving] (a positive velocity). A train that stands
		 * without a mark (a stop no [FrontStand] names, such as a mid-block standstill, or an approved train still
		 * waiting for its entry) does not progress (kotlin-tech-lead review of #1680). Never a [held] train (a hold
		 * ends only by a dispatcher command, ADR part 2 §2.5) and never a [terminated] one.
		 */
		fun progresses(
			stand: FrontStand?,
			moving: Boolean,
			dwelling: Boolean,
			held: Boolean,
			terminated: Boolean
		): Boolean = !terminated && !held && (dwelling || (stand == null && moving))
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
 * The answer of [StallDeferral.verdict] (Issue #1675).
 *
 * @property backedBy a progressing train at the end of the wait's backing chain; `null` when the wait is not backed
 * @property cycle a wait-for cycle among the unbacked waiters, in wait order; `null` when none is known
 */
internal data class StallVerdict(
	val backedBy: String?,
	val cycle: List<String>?
)

/** What a train does at the stall horizon or at a re-check (Issue #1675). */
internal sealed interface StallDecision {
	/** The wait is backed by [backedBy] and shorter than the hard bound: wait on, re-check at [recheckAt]. */
	data class Defer(
		val backedBy: String,
		val recheckAt: Double
	) : StallDecision

	/** Stop the run; [reason] is appended to today's message, `null` adds nothing. */
	data class Stop(
		val reason: String?
	) : StallDecision
}

/**
 * The decision for a wait that started at [waitSince], asked at [now] under the hard bound [hardBoundSeconds]
 * (Issue #1675): not backed, stop now (naming a wait-for cycle when one is known); backed but at the bound, stop and
 * name the bound; else defer to the next re-check, [OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS] later and never past
 * the bound.
 */
internal fun StallVerdict.decideAtHorizon(
	waitSince: Double,
	now: Double,
	hardBoundSeconds: Double
): StallDecision {
	val backer = backedBy ?: return StallDecision.Stop(cycle?.let(::cycleReason))
	val bound = waitSince + hardBoundSeconds
	if (now >= bound) {
		return StallDecision.Stop(
			"The trains ahead still progressed, but the wait passed the bound of ${hardBoundSeconds.toInt()} s."
		)
	}
	return StallDecision.Defer(backer, minOf(now + OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS, bound))
}

private fun cycleReason(cycle: List<String>): String =
	"No train ahead can progress: wait-for cycle ${(cycle + cycle.first()).joinToString(" -> ")}."
