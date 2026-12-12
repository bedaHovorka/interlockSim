/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.ports.denial.Denial

/**
 * Actuator port for the hold of a train (command-model ADR part 2 §2.5), symmetric with [NetworkActuatorPort]
 * for railway infrastructure commands. The low-level command `Hold(train, release)` calls [hold] and
 * `ReleaseHold(train)` calls [releaseHold]; the emergency hold of #1484 and the `hold_train` tool of SP9 (b)
 * become those commands too.
 *
 * **Railway meaning.** A held train does not pass its hold signal: the signal it stands at, or else the next
 * signal ahead of it. While the hold lasts that signal shows STOP for this train. [HoldRelease] says when the
 * hold ends; when it ends, the port clears the signal again if the train's route is still set.
 *
 * Trains are named by string, as on [NetworkActuatorPort], so the port stays free of live domain objects.
 *
 * **Thread.** Simulation thread only: at the control-step drain, where `NetworkCommandExecutor` carries out the
 * low-level commands.
 *
 * Before #1483 this was a `fun interface` with a timed `holdTrain(trainId, holdDurationSeconds)`; the timed form
 * is now `hold(trainId, HoldRelease.AtSimTime(t_D + d))`, with t_D the simulated time at the drain.
 *
 * @see DefaultTrainLifecyclePort
 * @since Issue #556 (SP2b.1 — Goal 10); shape of ADR part 2 §2.5 since Issue #1483
 */
interface TrainLifecyclePort {
	/**
	 * Holds [trainId] at its hold signal until [release].
	 *
	 * @return [HoldOutcome.Accepted], or [HoldOutcome.Refused] with the commit denial: `DROPPED_INVALID` for a
	 *   train that is not active, already held or has no signal left ahead, and for a give-way hold whose
	 *   other train can no longer pass the point.
	 */
	fun hold(
		trainId: String,
		release: HoldRelease
	): HoldOutcome

	/**
	 * Ends the hold of [trainId] now.
	 *
	 * @return [HoldOutcome.Accepted], or [HoldOutcome.Refused] with `NO_ROUTE_HELD` when the train is not held.
	 */
	fun releaseHold(trainId: String): HoldOutcome

	/**
	 * The hold of the emergency channel (Issue #1484): `Hold(trainId, OnRelease)`. A port that keeps a hold table
	 * upgrades a held train's hold to `OnRelease` instead of refusing it (ruling E6), and a second emergency hold is
	 * accepted again, changing nothing.
	 */
	fun holdForEmergency(trainId: String): HoldOutcome = hold(trainId, HoldRelease.OnRelease)
}

/**
 * The answer of [TrainLifecyclePort.hold] and [TrainLifecyclePort.releaseHold].
 *
 * @since Issue #1483 (Goal 9B SP5.10)
 */
sealed interface HoldOutcome {
	/** The hold was installed, or ended. */
	data object Accepted : HoldOutcome

	/** Nothing changed: [denial] says why. */
	data class Refused(
		val denial: Denial
	) : HoldOutcome
}
