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

import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Which observation shows what the last dispatcher cycle did (Issue #1833, ruling of the agent-architect).
 *
 * The simulation thread publishes the observation of step N, wakes the driver and only then drains the commands of
 * that step. A cycle that starts at once can read an observation that does not hold its own last commands, so the
 * model is offered the same route again. The rule: after a cycle that handed a batch over, the next cycle starts only
 * on an observation O later than the drain D that carried the batch out. The simulation never waits.
 *
 * - **Covered.** A batch is covered by the first drain that began after the routing thread settled it (posted it, or
 *   published its refusals). In SEMI_AUTO it is covered only once no row of it is held or waits for its outcome.
 * - **Emergency only.** A cycle that posted an emergency and handed no batch over waits for the second observation
 *   after the last one published at its end.
 * - **Bound.** [BOUND_STEPS] control steps after the hand-over the next cycle starts anyway, with a WARN. A passing
 *   run has none ([forcedOpenings]).
 *
 * Threads: [beforeDrain] and [afterDrain] are the simulation thread's, [cycleEnded] and [admits] the driver's;
 * [permits] is a read that changes nothing.
 *
 * @param settledCycleId the highest cycle id the routing thread has settled
 * @param heldCycleIds the cycles that still have a SEMI_AUTO row open
 * @param publishedTick the tick of the latest published observation
 */
class SettledPictureGate(
	private val settledCycleId: () -> Long,
	private val heldCycleIds: () -> Set<Long>,
	private val publishedTick: () -> Long
) {
	/** The newest drain that covered more cycles than the one before it: every cycle up to [cycleId], at [drainTick]. */
	private data class Covered(
		val cycleId: Long,
		val drainTick: Long
	)

	/** What the next cycle waits for: the batch of cycle [cycleId], or only an emergency (`null`), since [endedAt]. */
	private data class Awaited(
		val cycleId: Long?,
		val endedAt: Long
	)

	@Volatile
	private var covered = Covered(0L, 0L)

	@Volatile
	private var awaited: Awaited? = null

	/** [settledCycleId] as [beforeDrain] read it; simulation thread only. */
	private var settledAtDrain = 0L

	/** The observations a cycle was refused on. */
	@Volatile
	var refusedObservations: Long = 0L
		private set

	/** The cycles that started only because [BOUND_STEPS] had passed. */
	@Volatile
	var forcedOpenings: Long = 0L
		private set

	/** Simulation thread, before it drains: a batch settled from now on counts for the next drain. */
	fun beforeDrain() {
		settledAtDrain = settledCycleId()
	}

	/** Simulation thread, after the drain at [drainTick], also an empty one. */
	fun afterDrain(drainTick: Long) {
		val held = heldCycleIds().minOrNull()
		val upTo = if (held == null) settledAtDrain else minOf(settledAtDrain, held - 1)
		if (upTo > covered.cycleId) covered = Covered(upTo, drainTick)
	}

	/**
	 * Driver thread, at the end of a cycle: it handed the batch of cycle [batchCycleId] over (`null`: none), and it
	 * posted an emergency if [postedEmergency].
	 */
	fun cycleEnded(
		batchCycleId: Long?,
		postedEmergency: Boolean
	) {
		awaited =
			if (batchCycleId == null && !postedEmergency) {
				null
			} else {
				Awaited(batchCycleId, publishedTick())
			}
	}

	/** Whether a cycle may start on the observation of [observedTick]; counts nothing. */
	fun permits(observedTick: Long): Boolean {
		val waiting = awaited ?: return true
		return shows(waiting, observedTick) || observedTick >= waiting.endedAt + BOUND_STEPS
	}

	/** Driver thread: [permits], counted; a cycle that may start ends the wait. */
	fun admits(observedTick: Long): Boolean {
		val waiting = awaited ?: return true
		if (!permits(observedTick)) {
			refusedObservations++
			return false
		}
		if (!shows(waiting, observedTick)) {
			forcedOpenings++
			logger.warn {
				"Settled picture: cycle ${waiting.cycleId} is not on the observation $observedTick after " +
					"$BOUND_STEPS control steps; the next dispatcher cycle starts without it"
			}
		}
		awaited = null
		return true
	}

	private fun shows(
		waiting: Awaited,
		observedTick: Long
	): Boolean {
		if (waiting.cycleId == null) return observedTick >= waiting.endedAt + EMERGENCY_STEPS
		val drain = covered
		return drain.cycleId >= waiting.cycleId && observedTick > drain.drainTick
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/** The control steps after which the wait ends although no drain has covered the batch. */
		const val BOUND_STEPS: Long = 5L

		/** An emergency posted at the latest published tick L is drained at L + 1 at the latest, and shown from L + 2. */
		private const val EMERGENCY_STEPS: Long = 2L
	}
}
