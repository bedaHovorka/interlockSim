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

import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition

/**
 * A low-level command: the translator's output, carried out on the simulation thread at the drain
 * (command-model ADR part 2 §2.4). Low-level commands travel in a [LowLevelBatch] through the
 * [LowLevelCommandQueue].
 *
 * @property author who decided the command; inherited from the high-level parent. `null` only when the
 *   parent reached the applier without an author (an unattributed command, #1477), never a default.
 * @property parentSeq the 0-based position, in its cycle's high-level batch, of the [HighLevelCommand]
 *   this command was translated from. With the batch's [LowLevelBatch.cycleId] it names the parent; the
 *   run-wide seq of a command is assigned at the drain (#1482).
 * @since Issue #1478 (Goal 9B SP5.5)
 */
sealed interface LowLevelCommand {
	val author: ActionAuthor?
	val parentSeq: Long

	/**
	 * Set the route [routeKey] for [train] from [fromName] to [toName]. [precondition] is what the kernel
	 * re-checks at the drain (#1465); `null` for the inline translation of a `ReservePath`, which also has no
	 * [routeKey]: as today, the kernel picks the route between the two endpoints.
	 * [countsBlockTransition] is true only for that translation (ADR part 2 §2.4).
	 *
	 * [afterReleaseOf] is the reroute link: the id of the route whose cancellation, carried out earlier at
	 * the *same* drain, must have gone through (granted, or deferred in the approach lock; not refused) for this
	 * route request to be carried out; a replacement whose cancellation was refused is not carried out
	 * ([LowLevelDrain], command-model ADR part 2 §2.3, the reroute row). After a deferral the kernel grants the
	 * replacement only if all its sections are free ([cz.vutbr.fit.interlockSim.ports.RouteRecheck.replacesRouteId],
	 * Issue #1639). Only the translation of a `reroute` sets it; `null` otherwise.
	 *
	 * [afterSetRouteOf] is the chain link of a multi-route `set_route` (Issue #1639; traffic-simulation-expert ruling
	 * 2026-12-12): the route key of the route before this one in the same chain, set by the command right before it
	 * at the same drain. Unless that route was granted, this one is not carried out ([LowLevelDrain]): a later route
	 * is never set without the route before it. `null` for the first route of a chain and every other command.
	 */
	data class SetRoute(
		val train: String,
		val fromName: String,
		val toName: String,
		val routeKey: String?,
		val precondition: RoutePrecondition?,
		val countsBlockTransition: Boolean = false,
		val afterReleaseOf: String? = null,
		override val author: ActionAuthor?,
		override val parentSeq: Long,
		val afterSetRouteOf: String? = null
	) : LowLevelCommand

	/** Release the route [routeId] and its chain, worked out at commit (ADR part 2 §2.4). */
	data class ReleaseRoute(
		val routeId: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** V1 `cancel_route` only: today's by-train release of [train]'s holding. */
	data class ReleaseTrainRoutes(
		val train: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** V1 `request_route` only: today's endpoint request from [fromName] to [toName], with no precondition. */
	data class RequestTrainRoute(
		val train: String,
		val fromName: String,
		val toName: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** Keep the route [routeId] set against the simulator's expiry. */
	data class RenewRoute(
		val routeId: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** Admit the queued train [train]. */
	data class AdmitTrain(
		val train: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** Hold [train] at its hold signal until [release] (ADR part 2 §2.5). */
	data class Hold(
		val train: String,
		val release: HoldRelease,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand {
		init {
			require(train.isNotBlank()) { "train must be non-blank" }
		}
	}

	/** End the hold of [train]. */
	data class ReleaseHold(
		val train: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** The single switch operation: set [switchName] to [conf]. `OPERATOR` in MANUAL mode only. */
	data class SetSwitch(
		val switchName: String,
		val conf: RailSwitch.Conf,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : LowLevelCommand

	/** A command the emergency channel accepts (ADR part 2 §2.6); it reads no snapshot. */
	sealed interface Restricting : LowLevelCommand

	/** Put the signal of the route [routeId] to STOP, then cancel the route and its chain. */
	data class EmergencyCancel(
		val routeId: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : Restricting

	/** Hold [train] with no automatic release (`Hold(train, OnRelease)`); posted by `EMERGENCY_SYSTEM`. */
	data class EmergencyHold(
		val train: String,
		override val author: ActionAuthor?,
		override val parentSeq: Long
	) : Restricting
}
