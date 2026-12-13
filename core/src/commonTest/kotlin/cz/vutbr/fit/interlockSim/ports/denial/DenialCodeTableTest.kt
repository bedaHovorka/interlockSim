/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.9 (#1464): the denial vocabulary of #1463, one fixed class, stage and subtype per code.
 */
package cz.vutbr.fit.interlockSim.ports.denial

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass.NEVER
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass.REPLAN
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass.WAIT
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage.COMMIT
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage.PRE_CHECK
import cz.vutbr.fit.interlockSim.ports.denial.DenialSubtype.CONTENTION
import cz.vutbr.fit.interlockSim.ports.denial.DenialSubtype.GEOMETRIC
import cz.vutbr.fit.interlockSim.ports.denial.DenialSubtype.PLAIN
import cz.vutbr.fit.interlockSim.ports.denial.DenialSubtype.STALE
import kotlin.test.Test

/**
 * The #1463 table (with the 2026-11-27 amendment and the #1464 ruling R2), one row per [DenialCode]: a
 * code's class, stage and [Denial] subtype are fixed by the code and never by the payload. The table is
 * exhaustive: a new code fails [tableCoversEveryCode] until it has a row here.
 */
class DenialCodeTableTest {
	private data class Row(
		val denialClass: DenialClass,
		val stage: DenialStage,
		val subtype: DenialSubtype
	)

	private val table: Map<DenialCode, Row> =
		mapOf(
			// Commit codes, the former ApplyFailureCode names (CONDITION_FAILED deleted, #1463 Q2)
			DenialCode.NO_ROUTE_EXISTS to Row(NEVER, COMMIT, PLAIN),
			DenialCode.ALL_PATHS_BLOCKED to Row(WAIT, COMMIT, CONTENTION),
			DenialCode.CONFLICT to Row(WAIT, COMMIT, CONTENTION),
			DenialCode.ORIGIN_NOT_CONTIGUOUS to Row(REPLAN, COMMIT, PLAIN),
			DenialCode.GEOMETRICALLY_IMPOSSIBLE to Row(NEVER, COMMIT, GEOMETRIC),
			DenialCode.DIVERGES_FROM_HELD_ROUTE to Row(REPLAN, COMMIT, PLAIN),
			DenialCode.UNRESOLVED_ENDPOINT to Row(NEVER, COMMIT, PLAIN),
			DenialCode.CAP_EXCEEDED_APPLY to Row(WAIT, COMMIT, PLAIN),
			DenialCode.APPROVE_REJECTED to Row(NEVER, COMMIT, PLAIN),
			DenialCode.DROPPED_INVALID to Row(NEVER, COMMIT, PLAIN),
			// Commit codes new in #1464
			DenialCode.ROUTE_SEARCH_INCONCLUSIVE to Row(NEVER, COMMIT, PLAIN),
			DenialCode.PRECONDITION_CHANGED to Row(REPLAN, COMMIT, DenialSubtype.PRECONDITION_CHANGED),
			DenialCode.STALE_SNAPSHOT to Row(REPLAN, COMMIT, STALE),
			DenialCode.RELEASE_REFUSED to Row(WAIT, COMMIT, PLAIN),
			DenialCode.UNRESOLVED_TRAIN to Row(NEVER, COMMIT, PLAIN),
			// Pre-check codes, the former RejectionCode names
			DenialCode.UNKNOWN_TRAIN to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.BLANK_ARGUMENT to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.UNKNOWN_ENDPOINT to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.ENDPOINT_IS_BLOCK_ID to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.TRAIN_ALREADY_ACTIVE to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.TRAIN_NOT_QUEUED to Row(WAIT, PRE_CHECK, PLAIN),
			DenialCode.CAPACITY_FULL to Row(WAIT, PRE_CHECK, PLAIN),
			DenialCode.TRAIN_ALREADY_EXITED to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.ROUTE_HELD_TO_DIFFERENT_TARGET to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.TRAIN_NOT_ADMITTED to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.TARGET_NOT_TRAIN_DESTINATION to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.TARGET_NOT_NEXT_SECTION to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.ROUTE_SPANS_ENTRY_TO_EXIT to Row(NEVER, PRE_CHECK, PLAIN),
			DenialCode.NO_FREE_PATH to Row(WAIT, PRE_CHECK, PLAIN),
			DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.NO_ROUTE_HELD to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.TRAIN_ON_RESERVED_BLOCK to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.DUPLICATE_ACTION_THIS_TICK to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.ACTION_LIMIT_EXCEEDED to Row(WAIT, PRE_CHECK, PLAIN),
			// Pre-check codes new in #1464 (zero count until their producers land)
			DenialCode.TARGET_NOT_TOWARD_OWN_EXIT to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.HOLDING_FOR_OWN_EXIT to Row(WAIT, PRE_CHECK, PLAIN),
			DenialCode.AMBIGUOUS_TARGET to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.HOLD_CONFLICTS_WITH_ROUTE to Row(REPLAN, PRE_CHECK, PLAIN),
			DenialCode.TRAIN_DWELLING to Row(WAIT, PRE_CHECK, PLAIN)
		)

	@Test
	fun tableCoversEveryCode() {
		assertThat(DenialCode.entries.toSet(), name = "codes").isEqualTo(table.keys)
		assertThat(DenialCode.entries.size, name = "code count").isEqualTo(41)
	}

	@Test
	fun everyCodeHasItsClassStageAndSubtype() {
		for (code in DenialCode.entries) {
			val row = table.getValue(code)
			assertThat(Row(code.denialClass, code.stage, code.subtype), name = code.name).isEqualTo(row)
		}
	}

	@Test
	fun conditionFailedIsNotACode() {
		assertThat(DenialCode.entries.map { it.name }.contains("CONDITION_FAILED"), name = "CONDITION_FAILED")
			.isEqualTo(false)
	}

	@Test
	fun aDenialReadsItsClassAndStageFromItsCode() {
		val denial = Denial.Plain(DenialCode.ORIGIN_NOT_CONTIGUOUS, "detail")

		assertThat(denial.denialClass).isEqualTo(REPLAN)
		assertThat(denial.stage).isEqualTo(COMMIT)
		assertThat(denial.reason(), name = "reason() is the detail").isEqualTo("detail")
	}

	@Test
	fun eachSubtypeRejectsACodeOfAnotherSubtype() {
		assertFailure { Denial.Plain(DenialCode.ALL_PATHS_BLOCKED, "d") }.isInstanceOf(IllegalArgumentException::class)
		assertFailure { Denial.Contention(DenialCode.NO_ROUTE_EXISTS, "d") }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure {
			Denial.Geometric(
				DenialCode.CONFLICT,
				"d",
				reason = GeometricReason.REAR_FACING_END,
				candidateIndex = 0,
				count = 1
			)
		}.isInstanceOf(IllegalArgumentException::class)
		assertFailure { Denial.Stale(DenialCode.PRECONDITION_CHANGED, "d", n = 1, d = 4, k = 2) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { Denial.PreconditionChanged(DenialCode.STALE_SNAPSHOT, "d", n = 1, d = 2) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun eachSubtypeAcceptsItsOwnCode() {
		val all =
			listOf(
				Denial.Plain(DenialCode.NO_ROUTE_EXISTS, "d"),
				Denial.Contention(DenialCode.CONFLICT, "d"),
				Denial.Geometric(
					DenialCode.GEOMETRICALLY_IMPOSSIBLE,
					"d",
					reason = GeometricReason.UNCONFIGURABLE_SWITCH,
					candidateIndex = null,
					count = 1
				),
				Denial.Stale(DenialCode.STALE_SNAPSHOT, "d", n = 1, d = 4, k = 2),
				Denial.PreconditionChanged(
					DenialCode.PRECONDITION_CHANGED,
					"d",
					conflictAt = ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)"),
					n = 1,
					d = 2
				)
			)
		assertThat(all.map { it.code.subtype }, name = "subtypes")
			.isEqualTo(listOf(PLAIN, CONTENTION, GEOMETRIC, STALE, DenialSubtype.PRECONDITION_CHANGED))
	}
}
