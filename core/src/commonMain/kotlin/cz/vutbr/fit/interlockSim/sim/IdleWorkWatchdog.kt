/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import kotlin.math.max

/**
 * The clock of the watchdog's idle-work trigger (Issue #1485, trigger 2): a pure state machine, fed on the
 * simulation thread at each control step, so its verdict replays.
 *
 * Idle time is counted in simulated seconds from the later of two moments (traffic-simulation-expert ruling
 * R2): the last command carried out ([noteCommandCarriedOut]), and the control step at which actionable work
 * began after a step with none. [atControlStep] fires at the first step at which work is actionable and the
 * idle time exceeds [boundSimSeconds]. While the effective dispatcher mode is MANUAL the idle time restarts at
 * every step: commands are dropped there by design and the operator acts outside the drain.
 *
 * What counts as a command carried out is the caller's (ruling R3): an `APPLIED` outcome of the dispatcher's
 * drain, by any author. A refusal is never noted, so a model that sends only refused commands cannot keep a
 * dead run alive. What counts as actionable work is `ShuntingLoop.hasActionableWork`.
 *
 * Fires once per run: after the first fire every later step answers `false`. Each run starts a fresh simulation at
 * simulated time 0. No production path runs one context twice today (the GUI and the console start each example
 * context once, and a `ShuntingLoop` cannot run twice). Should one clock ever outlive a run, a step or a command
 * noted at a time earlier than the last one seen means a new run and calls [reset]. Edge case: a previous run
 * that ended at t=0 is not detected, which is harmless (a fire needs `simTime > bound > 0` and every carried
 * time is 0).
 *
 * SEMI_AUTO is intended to count as activity: its approval blocks the simulation thread with a modal dialog today
 * (ADR section 4), so simulated time and the idle clock stand still while the operator reads, and an approval
 * commits as an APPLIED outcome and resets the clock. MANUAL differs because the operator acts outside the drain,
 * where the sink cannot see it. After #1440 the flow is pause, approve, resume, and a pause also freezes
 * simulated time.
 *
 * @property boundSimSeconds The idle bound in simulated seconds ([boundFor]).
 * @since Issue #1485 (Goal 9B SP5.12)
 */
class IdleWorkWatchdog(
	val boundSimSeconds: Double
) {
	init {
		require(boundSimSeconds > 0.0 && boundSimSeconds.isFinite()) {
			"The idle bound must be a positive number of simulated seconds, was $boundSimSeconds"
		}
	}

	/** The simulated time of the last command carried out; `null` before the first one. */
	private var lastCommandAt: Double? = null

	/** The simulated time of the step at which the pending work began; `null` while no work is pending. */
	private var workSince: Double? = null

	private var fired: Boolean = false

	/** The latest simulated time fed to this clock; `null` before the first feed. */
	private var lastSeenAt: Double? = null

	/** Clears the clock for a new run: the last command, the pending work and the fire. */
	fun reset() {
		lastCommandAt = null
		workSince = null
		fired = false
	}

	private fun noteTime(simTime: Double) {
		val seen = lastSeenAt
		if (seen != null && simTime < seen) reset()
		lastSeenAt = simTime
	}

	/** Notes a command carried out at [simTime]: the idle time restarts there. */
	fun noteCommandCarriedOut(simTime: Double) {
		noteTime(simTime)
		lastCommandAt = simTime
	}

	/**
	 * The check of one control step at [simTime].
	 *
	 * @param actionable Whether some train has actionable work at this step.
	 * @param manualMode Whether the effective dispatcher mode is MANUAL.
	 * @return `true` exactly once: at the first step at which the run is idle for longer than [boundSimSeconds].
	 */
	fun atControlStep(
		simTime: Double,
		actionable: Boolean,
		manualMode: Boolean
	): Boolean {
		noteTime(simTime)
		if (fired) return false
		if (!actionable) {
			workSince = null
			return false
		}
		if (manualMode || workSince == null) {
			workSince = simTime
			return false
		}
		val idleSince = max(checkNotNull(workSince), lastCommandAt ?: Double.NEGATIVE_INFINITY)
		fired = simTime - idleSince > boundSimSeconds
		return fired
	}

	companion object {
		/**
		 * The running time allowed on top of the longest planned dwell (ruling R2): above the 180 s ownership-
		 * conflict horizon of `Train`, so a stuck conflict still ends by its own error stop first, and 4.3 times
		 * the longest measured Praha journey (70 s).
		 */
		const val RUNNING_TIME_ALLOWANCE_SECONDS: Double = 300.0

		/** The default idle bound in simulated seconds (ruling R2), before the #1445 model profile replaces it. */
		const val DEFAULT_BOUND_SIM_SECONDS: Double = 300.0

		/**
		 * The idle bound of a run: [configured], or the longest planned dwell of the scenario plus
		 * [RUNNING_TIME_ALLOWANCE_SECONDS] when that is longer, so a correct give-way behind a dwelling train
		 * never fails the run (railway-civil-engineer note on #1485). The dwell term is 0 while the scenario
		 * plans no dwell (no timetable wired, #1447), so such a run keeps its configured bound.
		 */
		fun boundFor(
			configured: Double,
			longestPlannedDwellSeconds: Double
		): Double {
			val dwellTerm =
				if (longestPlannedDwellSeconds > 0.0) longestPlannedDwellSeconds + RUNNING_TIME_ALLOWANCE_SECONDS else 0.0
			return max(configured, dwellTerm)
		}
	}
}
