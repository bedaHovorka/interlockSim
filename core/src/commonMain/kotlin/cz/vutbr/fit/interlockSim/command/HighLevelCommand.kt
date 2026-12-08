/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

/**
 * A high-level dispatching command: what a dispatcher (the LLM, a script, the rule-based arm) decides in
 * one cycle, before the translator turns it into [LowLevelCommand]s (command-model ADR part 2 §2.7, which
 * replaces `DispatchAction` by this type).
 *
 * The subtypes mirror the eight tools of surface V2, plus the two V1-only commands that keep today's V1
 * behaviour, the inline rule-based hop [ReservePath] and the transitional timed hold [HoldFor]. A high-level command names no author and carries
 * no tick: the author is given with the batch to the translator, and every low-level command inherits it
 * ([LowLevelCommand.author]); the ticks O and N travel with the low-level batch ([LowLevelBatch]).
 *
 * `:core` has no high-level queue (ADR part 1 §1): inline arms call the translator on the simulation
 * thread, and only the LLM arm hands a batch over to the routing thread, through the high-level hand-off
 * in `:dispatcher-agent` (#1481).
 *
 * @since Issue #1478 (Goal 9B SP5.5)
 */
sealed interface HighLevelCommand {
	/** `approve_train(train)`: admit a queued train. */
	data class ApproveTrain(
		val train: String
	) : HighLevelCommand

	/**
	 * `set_route(train, target, via?)`: set a route for [train] to [target]. [via], when given, is the
	 * first route key of the chain to take; without it, exactly one chain must reach the target.
	 */
	data class SetRoute(
		val train: String,
		val target: String,
		val via: String? = null
	) : HighLevelCommand

	/**
	 * `reroute(train, target, via?)`: cancel the train's live, not entered route (the chain cancel of ADR
	 * part 2 §2.4) and set one to another [target].
	 */
	data class Reroute(
		val train: String,
		val target: String,
		val via: String? = null
	) : HighLevelCommand

	/**
	 * `cancel_route(route, emergency?)`: cancel the route [routeId] (`R<n>`) and its chain. With
	 * [emergency] the command goes to the emergency channel as `EmergencyCancel` (ADR part 2 §2.6).
	 */
	data class CancelRoute(
		val routeId: String,
		val emergency: Boolean = false
	) : HighLevelCommand

	/** `renew_route(route)`: keep the route [routeId] set against the simulator's expiry. */
	data class RenewRoute(
		val routeId: String
	) : HighLevelCommand

	/** `hold_train(train, for_train, clear_of)`: hold [train] until [forTrain] has cleared [clearOf]. */
	data class HoldTrain(
		val train: String,
		val forTrain: String,
		val clearOf: String
	) : HighLevelCommand

	/** `release_hold(train)`: end the hold of [train]. */
	data class ReleaseHold(
		val train: String
	) : HighLevelCommand

	/** `no_op(reason?)`: a silent cycle; [reason] is at most eight words. */
	data class NoOp(
		val reason: String? = null
	) : HighLevelCommand

	/**
	 * V1 `request_route(train, from, to)` only: today's endpoint request. The translator passes the
	 * endpoints through unchanged into [LowLevelCommand.RequestTrainRoute] (ADR part 2 §2.4, §2.7).
	 */
	data class RequestRoute(
		val train: String,
		val fromName: String,
		val toName: String
	) : HighLevelCommand

	/**
	 * V1 `cancel_route(train)` only: today's by-train release, translated into
	 * [LowLevelCommand.ReleaseTrainRoutes] (ADR part 2 §2.7).
	 */
	data class CancelTrainRoutes(
		val train: String
	) : HighLevelCommand

	/**
	 * The inline rule-based arm's hop from the semaphore [fromSemaphoreName] to [toTargetName], today's
	 * `DispatchDecision.ReservePath`. Only its translation sets [LowLevelCommand.SetRoute.countsBlockTransition]
	 * (ADR part 2 §2.4). It stays until SP11.
	 */
	data class ReservePath(
		val train: String,
		val fromSemaphoreName: String,
		val toTargetName: String
	) : HighLevelCommand

	/**
	 * Transitional (#1480): today's `DispatchDecision.HoldTrain`, a hold of [train] for
	 * [holdDurationSeconds] simulated seconds, carried through the translator into
	 * [LowLevelCommand.Hold] with [HoldRelease.ForDuration] and on to today's
	 * `TrainLifecyclePort.holdTrain`, with no change of meaning. No tool writes it; #1483 removes it
	 * together with `DispatchDecision.HoldTrain` (ADR part 2 §2.5).
	 */
	data class HoldFor(
		val train: String,
		val holdDurationSeconds: Double
	) : HighLevelCommand
}
