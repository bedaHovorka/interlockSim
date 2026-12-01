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
 * Fires once: after the first fire every later step answers `false`.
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

	/** Notes a command carried out at [simTime]: the idle time restarts there. */
	fun noteCommandCarriedOut(simTime: Double) {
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
