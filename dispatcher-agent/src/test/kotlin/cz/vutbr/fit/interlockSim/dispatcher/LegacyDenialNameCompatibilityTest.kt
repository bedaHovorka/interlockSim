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

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The legacy agent codes are views of the typed vocabulary (#1463 Q6, KTL 3; Issue #1464 PR-B).
 *
 * Every former [RejectionCode] and [ApplyFailureCode] name except `CONDITION_FAILED` is a [DenialCode] of
 * the same name with the expected stage, and the run JSON's `rejectionsByCode` / `applyFailuresByCode` key
 * sets stay exactly the schema-13 sets minus `CONDITION_FAILED`, plus `TRAIN_DWELLING` (Issue #1590, schema 25). Every
 * code new in #1464 is outside both.
 */
@DisplayName("Legacy denial names stay the schema-13 views of DenialCode (Issue #1464)")
class LegacyDenialNameCompatibilityTest {
	@ParameterizedTest(name = "{0}")
	@EnumSource(ApplyFailureCode::class)
	fun `every apply failure code is the commit DenialCode of its name`(code: ApplyFailureCode) {
		assertThat(code.denialCode.name, name = "name").isEqualTo(code.name)
		assertThat(code.denialCode.stage, name = "stage").isEqualTo(DenialStage.COMMIT)
		assertThat(ApplyFailureCode.of(code.denialCode), name = "reverse lookup").isEqualTo(code)
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(RejectionCode::class)
	fun `every rejection code is the pre-check DenialCode of its name`(code: RejectionCode) {
		assertThat(code.denialCode.name, name = "name").isEqualTo(code.name)
		assertThat(code.denialCode.stage, name = "stage").isEqualTo(DenialStage.PRE_CHECK)
		assertThat(RejectionCode.of(code.denialCode), name = "reverse lookup").isEqualTo(code)
	}

	@Test
	fun `the apply failure names are the schema-13 set minus CONDITION_FAILED`() {
		assertThat(ApplyFailureCode.entries.map { it.name }.toSet()).isEqualTo(SCHEMA_13_APPLY_FAILURES)
	}

	@Test
	fun `the rejection names are the schema-13 set`() {
		assertThat(RejectionCode.entries.map { it.name }.toSet()).isEqualTo(SCHEMA_13_REJECTIONS)
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(
		DenialCode::class,
		names = [
			"ROUTE_SEARCH_INCONCLUSIVE", "PRECONDITION_CHANGED", "STALE_SNAPSHOT", "RELEASE_REFUSED",
			"UNRESOLVED_TRAIN", "TARGET_NOT_TOWARD_OWN_EXIT", "HOLDING_FOR_OWN_EXIT", "AMBIGUOUS_TARGET",
			"CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN", "HOLD_CONFLICTS_WITH_ROUTE"
		]
	)
	fun `a code new in 1464 has no legacy name`(code: DenialCode) {
		assertThat(ApplyFailureCode.of(code), name = "apply failure").isNull()
		assertThat(RejectionCode.of(code), name = "rejection").isNull()
	}

	@Test
	fun `a fresh run record keeps the schema-13 legacy key sets`() {
		val snapshot =
			DefaultDispatcherRunRecorder(
				"legacy",
				DispatcherArm.LLM_TOOL_CALLING,
				RunParameters(tickPeriodMs = 0L, historyN = 0, temperature = 0.0, maxActionsPerTick = 3, model = "", seed = null)
			).snapshot()

		assertThat(snapshot.applyFailuresByCode.keys, name = "applyFailuresByCode").isEqualTo(SCHEMA_13_APPLY_FAILURES)
		assertThat(snapshot.rejectionsByCode.keys, name = "rejectionsByCode").isEqualTo(SCHEMA_13_REJECTIONS)
	}

	private companion object {
		/** The `applyFailuresByCode` keys of a schema-13 file, without `CONDITION_FAILED`. */
		val SCHEMA_13_APPLY_FAILURES: Set<String> =
			setOf(
				"ALL_PATHS_BLOCKED",
				"CONFLICT",
				"NO_ROUTE_EXISTS",
				"UNRESOLVED_ENDPOINT",
				"APPROVE_REJECTED",
				"CAP_EXCEEDED_APPLY",
				"ORIGIN_NOT_CONTIGUOUS",
				"DROPPED_INVALID",
				"GEOMETRICALLY_IMPOSSIBLE",
				"DIVERGES_FROM_HELD_ROUTE"
			)

		/** The `rejectionsByCode` keys of a schema-13 file. */
		val SCHEMA_13_REJECTIONS: Set<String> =
			setOf(
				"UNKNOWN_TRAIN",
				"BLANK_ARGUMENT",
				"UNKNOWN_ENDPOINT",
				"ENDPOINT_IS_BLOCK_ID",
				"TRAIN_ALREADY_ACTIVE",
				"TRAIN_NOT_QUEUED",
				"CAPACITY_FULL",
				"TRAIN_ALREADY_EXITED",
				"ROUTE_ALREADY_HELD_TO_SAME_TARGET",
				"ROUTE_HELD_TO_DIFFERENT_TARGET",
				"TRAIN_NOT_ADMITTED",
				"TARGET_NOT_TRAIN_DESTINATION",
				"TARGET_NOT_NEXT_SECTION",
				"ROUTE_SPANS_ENTRY_TO_EXIT",
				"NO_FREE_PATH",
				"ORIGIN_NOT_AT_TRAIN_POSITION",
				"NO_ROUTE_HELD",
				"TRAIN_ON_RESERVED_BLOCK",
				"DUPLICATE_ACTION_THIS_TICK",
				"ACTION_LIMIT_EXCEEDED",
				// Issue #1590 (traffic-simulation-expert ruling, decision 6): the one later code with a legacy name.
				"TRAIN_DWELLING"
			)
	}
}
