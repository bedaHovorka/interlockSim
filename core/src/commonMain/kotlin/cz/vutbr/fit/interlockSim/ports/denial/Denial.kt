/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports.denial

/**
 * One typed refusal (#1463 Q1): a [code] with its fixed class and stage, the verbatim English prose as
 * [detail], and the facts a dispatcher needs to recover. Holds only strings, numbers, enums and switch
 * positions, never a live domain object.
 *
 * Every list is built in a deterministic order (scan order, sorted names or candidate order), never by
 * iterating a hash set, so a replayed run gives the same denials.
 *
 * @since Issue #1464
 */
sealed interface Denial {
	/** The code; fixes [denialClass], [stage] and the subtype. */
	val code: DenialCode

	/** Verbatim English prose; never parsed. */
	val detail: String

	/** The trains that hold the request back, first seen first. */
	val blockedBy: List<String>

	/** The element the request ran into, when one is known. */
	val conflictAt: ConflictElement?

	/** Endpoint names the dispatcher may ask for instead. */
	val alternatives: List<String>

	/** The class of [code]; never stored separately. */
	val denialClass: DenialClass get() = code.denialClass

	/** The stage of [code]; never stored separately. */
	val stage: DenialStage get() = code.stage

	/** The text a dispatcher shows today: [detail], byte for byte (#1464). */
	fun reason(): String = detail

	/**
	 * A refusal held by other trains: blocks, switch claims or an owned block.
	 *
	 * @property candidates what held each candidate, in candidate order
	 */
	data class Contention(
		override val code: DenialCode,
		override val detail: String,
		override val blockedBy: List<String> = emptyList(),
		override val conflictAt: ConflictElement? = null,
		override val alternatives: List<String> = emptyList(),
		val candidates: List<BlockedCandidateView> = emptyList()
	) : Denial {
		init {
			requireSubtype(code, DenialSubtype.CONTENTION)
		}
	}

	/**
	 * A permanent geometric impossibility.
	 *
	 * @property reason which impossibility fired first; `null` only for a refusal built by hand from its
	 *   prose (a test double of the port), which cannot classify it. The kernel always classifies.
	 * @property candidateIndex the candidate that hit it; `null` for a request-level reason
	 * @property count how many candidates failed geometrically
	 */
	data class Geometric(
		override val code: DenialCode,
		override val detail: String,
		override val blockedBy: List<String> = emptyList(),
		override val conflictAt: ConflictElement? = null,
		override val alternatives: List<String> = emptyList(),
		val reason: GeometricReason?,
		val candidateIndex: Int?,
		val count: Int
	) : Denial {
		init {
			requireSubtype(code, DenialSubtype.GEOMETRIC)
		}
	}

	/**
	 * A batch refused at the drain because its snapshot was too old: `d - n > k` (raised by #1480).
	 *
	 * @property n the tick of the snapshot the batch was planned on
	 * @property d the tick of the drain
	 * @property k the bound, in control steps
	 */
	data class Stale(
		override val code: DenialCode,
		override val detail: String,
		override val blockedBy: List<String> = emptyList(),
		override val conflictAt: ConflictElement? = null,
		override val alternatives: List<String> = emptyList(),
		val n: Long,
		val d: Long,
		val k: Int
	) : Denial {
		init {
			requireSubtype(code, DenialSubtype.STALE)
			require(k >= 0) { "Stale bound k must not be negative, was $k" }
			require(d - n > k) { "A drain at d=$d of a snapshot n=$n is within the bound k=$k, so it is not stale" }
		}
	}

	/**
	 * A command planned on snapshot [n] whose precondition no longer holds at drain [d] (#1465). The
	 * changed element is [conflictAt], which is required: the route origin ([ConflictKind.ENDPOINT]), a
	 * section ([ConflictKind.SECTION]), a switch ([ConflictKind.SWITCH]) or the route ([ConflictKind.ROUTE]).
	 *
	 * @property n the tick of the snapshot the command was planned on
	 * @property d the tick of the drain
	 */
	data class PreconditionChanged(
		override val code: DenialCode,
		override val detail: String,
		override val blockedBy: List<String> = emptyList(),
		override val conflictAt: ConflictElement? = null,
		override val alternatives: List<String> = emptyList(),
		val n: Long,
		val d: Long
	) : Denial {
		init {
			requireSubtype(code, DenialSubtype.PRECONDITION_CHANGED)
			require(conflictAt != null) { "A precondition-changed denial names the changed element" }
		}
	}

	/** Every other refusal: the code, the prose and the common fields. */
	data class Plain(
		override val code: DenialCode,
		override val detail: String,
		override val blockedBy: List<String> = emptyList(),
		override val conflictAt: ConflictElement? = null,
		override val alternatives: List<String> = emptyList()
	) : Denial {
		init {
			requireSubtype(code, DenialSubtype.PLAIN)
		}
	}
}

private fun requireSubtype(
	code: DenialCode,
	subtype: DenialSubtype
) = require(code.subtype == subtype) { "Denial code $code belongs to subtype ${code.subtype}, not $subtype" }
