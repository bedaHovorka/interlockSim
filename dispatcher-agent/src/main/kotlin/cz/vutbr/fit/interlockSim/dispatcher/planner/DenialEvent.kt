/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One typed refusal of a run, as the run JSON's `denials[]` stores it (#1463 Q6; Issue #1464, schema 19). It holds
 * no prose: the code, its class and stage, what the command was, and the facts a later analysis needs.
 *
 * The recorder sorts the events at snapshot time — by [tick], then the commit events by [seq], then the pre-check
 * events by [cycleId] and [actionIndex] — and counts [repeat] over that order, so a replayed run writes a
 * byte-equal array whatever order the two threads delivered the outcomes in.
 *
 * @property tick The dispatcher tick of the outcome (`AuthoredAction.tickIndex`): the tick that emitted the
 *   command. The drain tick D and the snapshot tick O are not carried to the outcome yet (#1478 / #1480).
 * @property seq A commit event's place in the drain order of the run's commit refusals; `null` for a pre-check one.
 * @property cycleId A pre-check event's cycle; `null` for a commit one. It mirrors [tick] until #1480 supplies a
 *   cycle id of its own.
 * @property actionIndex A pre-check event's place in the run's pre-check refusals; `null` for a commit one.
 * @property author The [cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor] name; `null` when unattributed.
 * @property trainId The command's train; empty when it named none.
 * @property command The command (`request_route`, `approve_train`, `cancel_route`, ...).
 * @property from The command's origin; empty when it has none.
 * @property to The command's target; empty when it has none.
 * @property code The `DenialCode` name.
 * @property denialClass The `DenialClass` name, written as `class`.
 * @property stage The `DenialStage` name.
 * @property detail For `GEOMETRICALLY_IMPOSSIBLE` only: the `GeometricReason` name, or
 *   [DefaultDispatcherRunRecorder.UNCLASSIFIED_DETAIL] for a denial built without one; `null` otherwise.
 * @property conflictKind The `ConflictKind` name of the element the request ran into; `null` when none.
 * @property conflictAt The name of that element; `null` when none or unnamed.
 * @property blockedBy The trains that held the request back, first seen first, at most three.
 * @property n The tick the command was planned on (`STALE_SNAPSHOT`, `PRECONDITION_CHANGED`); `null` otherwise.
 * @property d The tick of the drain (`STALE_SNAPSHOT`, `PRECONDITION_CHANGED`); `null` otherwise.
 * @property o The snapshot tick a pre-check read; `null` until the validator carries it (#1480).
 * @property repeat The count of consecutive identical refusals of this train ([RepeatCounter]); `0` for
 *   `STALE_SNAPSHOT`.
 * @since Issue #1464
 */
@Serializable
data class DenialEvent(
	val tick: Long,
	val seq: Long? = null,
	val cycleId: Long? = null,
	val actionIndex: Long? = null,
	val author: String? = null,
	val trainId: String = "",
	val command: String = "",
	val from: String = "",
	val to: String = "",
	val code: String,
	@SerialName("class")
	val denialClass: String,
	val stage: String,
	val detail: String? = null,
	val conflictKind: String? = null,
	val conflictAt: String? = null,
	val blockedBy: List<String> = emptyList(),
	val n: Long? = null,
	val d: Long? = null,
	val o: Long? = null,
	val repeat: Int = 0
)
