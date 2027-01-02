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

/**
 * The qualitative acceleration intent a reactive train agent decides on for the
 * current instant — the **decide** step of the SP2a sense → decide → act loop.
 *
 * A reactive train agent has a single physical control output: the train's target
 * speed (see [cz.vutbr.fit.interlockSim.ports.TrainActuatorPort]). Comparing the
 * decided [TrainAccelerationDecision.targetSpeedMps] with the train's current
 * velocity yields one of three intents, and a fourth one sends no command at all:
 *
 * - [ACCELERATE] — the permitted target speed is above the current velocity; the
 *   agent should raise the target so the kernel accelerates (within physics limits).
 * - [COAST] — the target speed matches the current velocity (within tolerance); hold
 *   the current speed. Also covers a stationary train that should stay stopped.
 * - [BRAKE] — the permitted target speed is below the current velocity; the agent
 *   should lower the target so the kernel brakes, for example in the SŽ D1 *Výstraha* case
 *   (allowing signal ahead, next signal STOP) or on a dispatcher hold.
 * - [NO_COMMAND] — a red (STOP) signal ahead: the engine already drives the approach to it, so the
 *   agent must not replace that approach (Issue #2011).
 *
 * @since Issue #553 (SP2a.2 — Goal 10 reactive train agent)
 */
enum class AccelerationTarget {
	/** Raise speed toward the permitted target. */
	ACCELERATE,

	/** Maintain the current speed (target ≈ current velocity, or hold a stop). */
	COAST,

	/** Reduce speed toward the permitted target (a hold, no authority, or Výstraha). */
	BRAKE,

	/** Leave the speed to the engine: no target speed is sent. */
	NO_COMMAND
}

/**
 * Result of the SP2a.2 *decide* step: the correct acceleration target for a train at
 * one simulation instant, derived purely from its [cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading].
 *
 * This is a *request*, not an accomplished fact — the **act** step (SP2a.3) applies
 * [targetSpeedMps] via [cz.vutbr.fit.interlockSim.ports.TrainActuatorPort.setTargetSpeed],
 * and the simulation kernel performs the actual acceleration/braking ramp within its
 * physics limits ([cz.vutbr.fit.interlockSim.domain.MAXIMAL_TRAIN_ACCELERATION],
 * [cz.vutbr.fit.interlockSim.domain.MINIMAL_TRAIN_DECELERATION]).
 *
 * @property target The qualitative intent (accelerate / coast / brake / no command).
 * @property targetSpeedMps The permitted target speed in **m/s** (≥ 0) the agent should
 *   command. `0.0` means "come to a stand": the kernel drops whatever the engine was doing and
 *   brakes on the braking law over the distance to the signal ahead. `null` exactly for
 *   [AccelerationTarget.NO_COMMAND]: nothing is sent, and the engine goes on with its leg.
 * @property rationale Short human-readable entries explaining why this target was chosen,
 *   for logging and observability (#799): any site that logs it must use [toRationaleLogSuffix],
 *   so every rationale shares one log shape.
 *
 * @since Issue #553 (SP2a.2 — Goal 10 reactive train agent)
 */
data class TrainAccelerationDecision(
	val target: AccelerationTarget,
	val targetSpeedMps: Double?,
	val rationale: List<String>
) {
	init {
		require((targetSpeedMps == null) == (target == AccelerationTarget.NO_COMMAND)) {
			"targetSpeedMps must be null for NO_COMMAND and only then, was $targetSpeedMps for $target"
		}
		require(targetSpeedMps == null || targetSpeedMps >= 0.0) { "targetSpeedMps must be >= 0, was $targetSpeedMps" }
	}
}

/**
 * Formats a rationale list as a log suffix: the empty string when the list is empty, otherwise
 * `" | rationale: [entry1; entry2; …]"` (SP2b.5). The single source of rationale formatting for every log line that
 * carries one; it moved here from the retired dispatcher decision type (Issue #1634).
 *
 * @since Issue #560 (SP2b.5 — Goal 10)
 */
fun List<String>.toRationaleLogSuffix(): String = if (isEmpty()) "" else " | rationale: [${joinToString("; ")}]"
