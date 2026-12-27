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

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Where a SEMI_AUTO row stands (Issue #1619). */
enum class SemiAutoRowState {
	/** Translated and held; the operator has not decided yet. */
	WAITING,

	/** Approved by the operator; the next drain takes it. */
	APPROVED,

	/** Taken by a drain (approved, or past K unapproved): its commit is under way. */
	POSTED,

	/** Rejected by the operator; recorded as `operatorRejected`, never a denial. */
	REJECTED,

	/** Committed with author `OPERATOR`. */
	COMMITTED,

	/** Refused `STALE_SNAPSHOT` (D − N > K), approved or not: the LLM plans it again (REPLAN). */
	STALE,

	/** Refused at commit with another code. */
	REFUSED,

	/** The run ended before a drain carried it out or refused it: it was never drained and can no longer be. */
	RUN_ENDED
}

/**
 * One SEMI_AUTO row: a translated [batch] of one parent decision or command, waiting for the operator.
 *
 * @property id the row's number, unique in its holder
 * @property batch the translated commands; N is [LowLevelBatch.snapshotTick]
 * @property summary the command in words (train, route or target), shown to the operator
 * @property heldBatch the batch as it was held, before a drain re-stamped it with author `OPERATOR`; the routed arm
 *   finds each command's parent decision by it
 * @property routed whether the routing thread held it, so its [LowLevelBatch.cycleId] is a routing cycle; an inline
 *   row (O = N = D) has none
 * @property approvedByOperator whether the operator approved the row; `false` for a row still held and for one a
 *   drain took past K without an approval (Issue #1729, F6: both commit or go stale under author `OPERATOR`)
 */
class SemiAutoRow internal constructor(
	val id: Long,
	val batch: LowLevelBatch,
	val summary: String,
	val heldBatch: LowLevelBatch = batch,
	val routed: Boolean = false,
	val approvedByOperator: Boolean = false
)

/**
 * What the GUI shows of one row (Issue #1619): [ageSteps] is D − N at the last drain (control steps, never wall
 * time, so a paused GUI freezes it), [stepsLeft] the drains before it goes stale, [outcome] the settled outcome
 * text, `null` while it is not settled.
 */
data class SemiAutoRowView(
	val id: Long,
	val summary: String,
	val snapshotTick: Long,
	val ageSteps: Long,
	val stepsLeft: Long,
	val state: SemiAutoRowState,
	val outcome: String?
) {
	/** Whether the row is settled (committed, stale, refused or rejected), so the operator may clear it. */
	val settled: Boolean get() = outcome != null
}

/**
 * The rows a drain at D takes from the holder: [toPost] (approved, or past K unapproved; re-stamped with author
 * `OPERATOR`, in holding order) and [rejected] (marked by the operator since the last drain).
 */
data class SemiAutoRowsDue(
	val toPost: List<SemiAutoRow>,
	val rejected: List<SemiAutoRow>
)

/**
 * The SEMI_AUTO row holder (Issue #1619; command-model ADR part 1 §1 and §4, settled): a row is translated when it is
 * posted, which stamps N, and waits here translated, not in the high-level hand-off and not in the low-level queue.
 * One holder per simulation context (bound `scoped`, never `single`).
 *
 * - **Producers** [hold] a row: the routing thread of the LLM arm at post time, and the simulation thread of an
 *   inline arm (O = N = D), each when the dispatcher mode is SEMI_AUTO.
 * - **The operator** (the EDT) only marks a row: [approve] or [reject], under the holder's lock. The EDT reads no
 *   simulation state and never waits for the simulation thread.
 * - **The drain** (the simulation thread, at D) [takeDue]s the approved rows, which commit at this first drain after
 *   approval, and every unapproved row with D − N > K ([stalenessBound]): both re-stamped with author `OPERATOR`,
 *   so the drain refuses the late ones `STALE_SNAPSHOT` with that author through the existing refusal reporting.
 *   It also takes the rejected rows, which it records as `operatorRejected` and never reports as a refusal.
 * - **Settled rows** stay visible, with their outcome, until the operator [clear]s them; only the newest
 *   [MAX_SETTLED_ROWS] are kept, so they never pile up in the dock. A waiting row is never dropped.
 *
 * K counts control steps (drains), never wall time: a GUI pause stops the drains, so it freezes a row's age.
 * Listeners ([addListener]) are called after each change on the thread that made it, on the routing thread under
 * the inbox lock, so they must not block or take locks; a GUI listener hands over to the EDT with `invokeLater`,
 * never `invokeAndWait`.
 *
 * Replaces the modal `SemiAutoApprovalGateway` (Issue #806), whose approver blocked the simulation thread.
 *
 * @param stalenessBound K, [LowLevelDrain.STALENESS_BOUND_STEPS]; there is no separate SEMI_AUTO bound
 * @since Issue #1619 (Goal 9B SP6.5)
 */
class SemiAutoRowHolder(
	private val stalenessBound: Int = LowLevelDrain.STALENESS_BOUND_STEPS
) {
	private class Entry(
		var row: SemiAutoRow,
		var state: SemiAutoRowState,
		var outcome: String? = null
	)

	private val lock = SynchronizedObject()
	private val entries = LinkedHashMap<Long, Entry>()
	private val listeners = mutableListOf<() -> Unit>()
	private var nextId = 1L
	private val lastDrainTick = atomic(NO_DRAIN)
	private var runEnded = false

	/** The routing cycles of the rows the run ended before they were drained; kept when such a row is cleared. */
	private val endedCycleIds = LinkedHashSet<Long>()

	/**
	 * Holds [batch] as a new waiting row described by [summary]; any producer thread. [routed]: the routing thread
	 * holds it, so the batch's cycle counts as undrained while the row waits ([pendingCycleIds]).
	 */
	fun hold(
		batch: LowLevelBatch,
		summary: String,
		routed: Boolean = false
	): SemiAutoRow {
		val row =
			synchronized(lock) {
				SemiAutoRow(nextId++, batch.copy(commands = batch.commands.toList()), summary, routed = routed).also {
					val entry = Entry(it, SemiAutoRowState.WAITING)
					if (runEnded) entry.endRunLocked()
					entries[it.id] = entry
				}
			}
		notifyListeners()
		return row
	}

	/** The operator approves row [id] (EDT): `true` when it was waiting; it commits at the next drain. */
	fun approve(id: Long): Boolean = mark(id, SemiAutoRowState.APPROVED)

	/** The operator rejects row [id] (EDT): `true` when it was waiting; the next drain records it. */
	fun reject(id: Long): Boolean = mark(id, SemiAutoRowState.REJECTED)

	private fun mark(
		id: Long,
		state: SemiAutoRowState
	): Boolean {
		val marked =
			synchronized(lock) {
				val entry = entries[id]
				if (entry == null || entry.state != SemiAutoRowState.WAITING) {
					false
				} else {
					entry.state = state
					true
				}
			}
		if (marked) notifyListeners()
		return marked
	}

	/**
	 * The simulation thread's take at drain [drainTick] (D): the rows due for posting and the rows rejected since the
	 * last take. A row is taken once.
	 */
	fun takeDue(drainTick: Long): SemiAutoRowsDue {
		val toPost = mutableListOf<SemiAutoRow>()
		val rejected = mutableListOf<SemiAutoRow>()
		val aged =
			synchronized(lock) {
				val previous = lastDrainTick.getAndSet(drainTick)
				takeDueLocked(drainTick, toPost, rejected)
				if (rejected.isNotEmpty()) dropOldSettledLocked()
				previous != drainTick && entries.values.any { it.state == SemiAutoRowState.WAITING }
			}
		// The GUI rebuilds nothing it need not: a drain that changed no row and aged no waiting row is silent.
		if (aged || toPost.isNotEmpty() || rejected.isNotEmpty()) notifyListeners()
		return SemiAutoRowsDue(toPost, rejected)
	}

	private fun takeDueLocked(
		drainTick: Long,
		toPost: MutableList<SemiAutoRow>,
		rejected: MutableList<SemiAutoRow>
	) {
		for (entry in entries.values) {
			val expired = drainTick - entry.row.batch.snapshotTick > stalenessBound
			when {
				entry.state == SemiAutoRowState.APPROVED ||
					(entry.state == SemiAutoRowState.WAITING && expired) -> {
					entry.row = entry.row.restampedByOperator(entry.state == SemiAutoRowState.APPROVED)
					entry.state = SemiAutoRowState.POSTED
					toPost += entry.row
				}

				entry.state == SemiAutoRowState.REJECTED && entry.outcome == null -> {
					entry.outcome = OUTCOME_REJECTED
					rejected += entry.row
				}
			}
		}
	}

	/** The simulation thread settles a posted row [id] with its final [state] and [outcome] text. */
	fun settle(
		id: Long,
		state: SemiAutoRowState,
		outcome: String
	) {
		synchronized(lock) {
			val entry = entries[id] ?: return
			if (state == SemiAutoRowState.RUN_ENDED) {
				entry.endRunLocked()
			} else {
				entry.state = state
				entry.outcome = outcome
			}
			dropOldSettledLocked()
		}
		notifyListeners()
	}

	/** Drops the oldest settled rows beyond [MAX_SETTLED_ROWS]; a row not settled is never dropped. */
	private fun dropOldSettledLocked() {
		val settled = entries.values.filter { it.outcome != null }
		settled.take((settled.size - MAX_SETTLED_ROWS).coerceAtLeast(0)).forEach { entries.remove(it.row.id) }
	}

	/** The operator clears a settled row [id]; `true` when it was settled and is gone. */
	fun clear(id: Long): Boolean {
		val cleared =
			synchronized(lock) {
				val entry = entries[id]
				entry?.outcome != null && entries.remove(id) != null
			}
		if (cleared) notifyListeners()
		return cleared
	}

	/** Every row, in holding order, as the GUI shows it. */
	fun views(): List<SemiAutoRowView> =
		synchronized(lock) {
			val drain = lastDrainTick.value
			entries.values.map { entry ->
				val n = entry.row.batch.snapshotTick
				val age = if (drain == NO_DRAIN) 0L else (drain - n).coerceAtLeast(0L)
				SemiAutoRowView(
					id = entry.row.id,
					summary = entry.row.summary,
					snapshotTick = n,
					ageSteps = age,
					stepsLeft = (stalenessBound - age).coerceAtLeast(0L),
					state = entry.state,
					outcome = entry.outcome
				)
			}
		}

	/**
	 * The routing cycles of the rows not drained yet (Issue #1619, review thread 3): routed rows waiting, approved,
	 * or posted with no outcome, and those the run ended before a drain ([endRun]). A row the routing thread held left the hand-off's outstanding count, so the run end
	 * reads it here; an inline row has no routing cycle and is never counted.
	 */
	fun pendingCycleIds(): Set<Long> =
		synchronized(lock) {
			entries.values
				.filter { it.row.routed && it.isUndrained() }
				.mapTo(LinkedHashSet(endedCycleIds)) { it.row.batch.cycleId }
		}

	private fun Entry.isUndrained(): Boolean =
		state == SemiAutoRowState.WAITING ||
			state == SemiAutoRowState.APPROVED ||
			(state == SemiAutoRowState.POSTED && outcome == null)

	/**
	 * The run ended (simulation thread, at `RunEnded`; Issue #1619): every open row is settled [OUTCOME_RUN_ENDED]
	 * (a rejected one [OUTCOME_REJECTED]), so after a Stop the panel stays readable and offers Clear, never Approve
	 * or Reject; a row held later (a batch routed after the last drain) is settled at once. Idempotent.
	 */
	fun endRun() {
		synchronized(lock) {
			runEnded = true
			for (entry in entries.values) {
				when {
					entry.outcome != null -> Unit
					entry.state == SemiAutoRowState.REJECTED -> entry.outcome = OUTCOME_REJECTED
					else -> entry.endRunLocked()
				}
			}
			dropOldSettledLocked()
		}
		notifyListeners()
	}

	/** Settles this open row [SemiAutoRowState.RUN_ENDED]; its routing cycle stays counted undrained. */
	private fun Entry.endRunLocked() {
		state = SemiAutoRowState.RUN_ENDED
		outcome = OUTCOME_RUN_ENDED
		if (row.routed) endedCycleIds += row.batch.cycleId
	}

	/** The number of rows waiting for the operator. */
	fun waitingRows(): Int = synchronized(lock) { entries.values.count { it.state == SemiAutoRowState.WAITING } }

	/**
	 * Adds [listener], called after each change on the thread that made it. On the routing thread that is under the
	 * hand-off inbox's lock (a row is held inside its settle), so a listener must not block or take locks: hand over
	 * with `invokeLater`, as the GUI does.
	 */
	fun addListener(listener: () -> Unit) {
		synchronized(lock) { listeners += listener }
	}

	/** Removes [listener]. */
	fun removeListener(listener: () -> Unit) {
		synchronized(lock) { listeners -= listener }
	}

	private fun notifyListeners() {
		val current = synchronized(lock) { listeners.toList() }
		current.forEach { it() }
	}

	companion object {
		/** The settled rows kept for the operator to read; an older one is dropped as a newer one settles. */
		const val MAX_SETTLED_ROWS = 5

		/** The outcome text of a committed row. */
		const val OUTCOME_COMMITTED = "committed"

		/** The outcome text of a stale row: the LLM's next cycle plans it again. */
		const val OUTCOME_STALE = "stale: replanned"

		/** The outcome text of a row the run ended before it was drained. */
		const val OUTCOME_RUN_ENDED = "run ended"

		/** The outcome text of a posted row whose commands the drain did not all carry out or refuse. */
		const val OUTCOME_NOT_CARRIED = "not carried out"

		/** The outcome text of a rejected row. */
		const val OUTCOME_REJECTED = "rejected"

		/** The outcome text of a row refused at commit with [code]. */
		fun refusedOutcome(code: String): String = "refused: $code"

		private const val NO_DRAIN = Long.MIN_VALUE
	}
}

/** This row with every command re-stamped with author `OPERATOR` (Issue #1619, ruling F3: approval re-stamps). */
private fun SemiAutoRow.restampedByOperator(approved: Boolean): SemiAutoRow =
	SemiAutoRow(
		id,
		batch.copy(commands = batch.commands.map { it.withAuthor(ActionAuthor.OPERATOR) }),
		summary,
		heldBatch = batch,
		routed = routed,
		approvedByOperator = approved
	)

/** This command with [author]; every other field kept. */
fun LowLevelCommand.withAuthor(author: ActionAuthor): LowLevelCommand =
	when (this) {
		is LowLevelCommand.SetRoute -> copy(author = author)
		is LowLevelCommand.ReleaseRoute -> copy(author = author)
		is LowLevelCommand.ReleaseTrainRoutes -> copy(author = author)
		is LowLevelCommand.RequestTrainRoute -> copy(author = author)
		is LowLevelCommand.RenewRoute -> copy(author = author)
		is LowLevelCommand.AdmitTrain -> copy(author = author)
		is LowLevelCommand.Hold -> copy(author = author)
		is LowLevelCommand.ReleaseHold -> copy(author = author)
		is LowLevelCommand.SetSwitch -> copy(author = author)
		is LowLevelCommand.EmergencyCancel -> copy(author = author)
		is LowLevelCommand.EmergencyHold -> copy(author = author)
	}

/** The command in words for a SEMI_AUTO row (Issue #1619): the train and its route or target. */
fun HighLevelCommand.rowSummary(): String =
	when (this) {
		is HighLevelCommand.ApproveTrain -> "admit train $train"
		is HighLevelCommand.SetRoute -> "set route for $train to $target" + (via?.let { " via $it" } ?: "")
		is HighLevelCommand.Reroute -> "reroute $train to $target" + (via?.let { " via $it" } ?: "")
		is HighLevelCommand.CancelRoute -> "cancel route $routeId"
		is HighLevelCommand.RenewRoute -> "renew route $routeId"
		is HighLevelCommand.HoldTrain -> "hold $train for $forTrain clear of $clearOf"
		is HighLevelCommand.ReleaseHold -> "release hold of $train"
		is HighLevelCommand.NoOp -> "no operation"
		is HighLevelCommand.RequestRoute -> "route for $train from $fromName to $toName"
		is HighLevelCommand.CancelTrainRoutes -> "cancel routes of $train"
		is HighLevelCommand.ReservePath -> "route for $train from $fromSemaphoreName to $toTargetName"
	}
