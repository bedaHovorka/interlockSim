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

import cz.vutbr.fit.interlockSim.domain.brakingSpeedWithin
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading

/**
 * SP2a.2 *decide* step for the reactive train agent (Issue #553).
 *
 * Pure, deterministic, side-effect-free policy that maps a first-person
 * [TrainPerceptionReading] to the correct [TrainAccelerationDecision] for the current
 * instant. It is the reflexive decision function of the SP2a sense → decide → act loop:
 * it does **not** plan routes, operate switches, or reason about other trains — it only
 * reacts to the signals, speed limit, and own kinematics the perception exposes
 * (matching the reactive-agent scope of Issue #537).
 *
 * ## Algorithm
 *
 * The policy first computes the **permitted target speed**, then classifies it against
 * the train's current [TrainPerceptionReading.velocity] into accelerate / coast / brake.
 *
 * The permitted target speed decodes the `(signalAheadAspect, nextSignalAheadAspect)`
 * pair exactly as the SŽ D1 distant-signal (*předvěst*) model prescribes — see the
 * [TrainPerceptionReading] KDoc "Předvěst / Výstraha are ENCODED by the 2-aspects pair":
 *
 * - **No authority** — `signalAheadAspect == null` (no reserved path): target `0.0` → brake to a stand.
 * - **STOP ahead** (red immediate signal): [AccelerationTarget.NO_COMMAND]. The train may run up to the
 *   signal, and the engine drives that approach itself. There are two ways into it. When the signal was at
 *   STOP as the train passed the last one, `Engine.onWarning` runs up to half speed, keeps the braking room
 *   and stands before the signal. When the signal goes to STOP after a target speed of this policy (an
 *   `Engine.accelerateTo` leg), the engine ends that leg and drives the same approach from there; if the train
 *   already had its speed, it keeps it until the braking room is used up. A target of `0.0` here
 *   replaced that approach at the next control step and spread the braking over the whole distance, so a
 *   train that had just started crawled at 0.3 m/s through a long block (Issue #2011).
 * - **Volno ahead** — immediate allowing and next allowing (or absent, i.e. within one
 *   semaphore of the destination InOut): target = `min(track limit, immediate allowed
 *   speed, next allowed speed)`, unrestricted running toward the permitted speed.
 * - **Výstraha** — immediate allowing but next `STOP`: the train may pass the immediate
 *   signal yet must brake to a stand at the **second** signal. The perception exposes only
 *   the immediate signal's distance (not the second's), so the policy caps the target to
 *   the speed from which the train can still stop within
 *   [TrainPerceptionReading.distanceToSignalAheadMetres] — a **fail-safe lower bound**:
 *   the second signal is at least as far as the immediate (`d_second ≥ d_immediate`), so
 *   `sqrt(2·a·d_immediate)` is no greater than the true `sqrt(2·a·d_second)` and is
 *   therefore conservative. This **extends** the kernel's one-signal "start on caution"
 *   brake ([Train] `Engine.onWarning`, which looks only one signal ahead) with a 2-signal
 *   Výstraha case enabled by the perception aspect pair.
 *
 * The track [TrainPerceptionReading.currentSpeedLimitMps] always caps the target — even a
 * FREE signal cannot license exceeding the physical track limit.
 *
 * ## Intent classification
 *
 * With target speed `t` and current velocity `v`:
 * `t > v + ε` → [AccelerationTarget.ACCELERATE]; `t < v − ε` → [AccelerationTarget.BRAKE];
 * otherwise [AccelerationTarget.COAST] (holding speed, or holding a stop when `t = v = 0`).
 * A decision without a target speed is [AccelerationTarget.NO_COMMAND].
 * `ε` = [SPEED_MATCH_TOLERANCE_MPS] absorbs floating-point and near-target jitter.
 *
 * @since Issue #553 (SP2a.2 — Goal 10 reactive train agent)
 */
object ReactiveTrainDecider {
	/**
	 * Speed band (m/s) within which a target speed is considered "matched" by the current
	 * velocity, yielding [AccelerationTarget.COAST] instead of a spurious accelerate/brake.
	 */
	const val SPEED_MATCH_TOLERANCE_MPS: Double = 0.1

	/**
	 * Decide the correct acceleration target for [reading].
	 *
	 * @param reading The train's first-person perception snapshot.
	 * @return The acceleration-target decision (intent + permitted target speed + rationale).
	 */
	fun decide(reading: TrainPerceptionReading): TrainAccelerationDecision {
		val immediate = reading.signalAheadAspect
		val next = reading.nextSignalAheadAspect

		// Red immediate signal — the engine's own approach ends before it.
		if (immediate == Signal.STOP) {
			return TrainAccelerationDecision(
				AccelerationTarget.NO_COMMAND,
				null,
				listOf("STOP signal ahead; the engine drives the approach")
			)
		}

		val (targetSpeed, reason) =
			when {
				// No reserved path ahead — no movement authority.
				immediate == null -> 0.0 to listOf("No path reserved ahead; hold")

				else -> permittedTargetForAllowingSignal(reading, immediate, next)
			}

		val target = classify(reading.velocity, targetSpeed)
		return TrainAccelerationDecision(target, targetSpeed, reason)
	}

	/**
	 * Permitted target speed when the immediate signal is allowing, decoding the second
	 * signal's aspect (Volno ahead vs. Výstraha) per SŽ D1.
	 */
	private fun permittedTargetForAllowingSignal(
		reading: TrainPerceptionReading,
		immediate: Signal,
		next: Signal?
	): Pair<Double, List<String>> {
		val base = minOf(reading.currentSpeedLimitMps, immediate.allowedSpeed())
		return when {
			// No second signal on the reserved route (near destination InOut): immediate governs.
			next == null -> {
				base to listOf("Clear ahead (no second signal); run to permitted speed")
			}

			// Volno ahead: cap by the second signal's allowed speed as well.
			next.isAllowing() -> {
				minOf(base, next.allowedSpeed()) to listOf("Volno ahead; run to permitted speed")
			}

			// Výstraha: second signal is STOP — brake so the train can stop by it.
			else -> {
				val brakeToStop = brakingSpeedWithin(reading.distanceToSignalAheadMetres)
				minOf(base, brakeToStop) to
					listOf("Výstraha (next signal STOP); reduce speed to stop at second signal")
			}
		}
	}

	private fun classify(
		velocity: Double,
		targetSpeed: Double
	): AccelerationTarget =
		when {
			targetSpeed > velocity + SPEED_MATCH_TOLERANCE_MPS -> AccelerationTarget.ACCELERATE
			targetSpeed < velocity - SPEED_MATCH_TOLERANCE_MPS -> AccelerationTarget.BRAKE
			else -> AccelerationTarget.COAST
		}
}
