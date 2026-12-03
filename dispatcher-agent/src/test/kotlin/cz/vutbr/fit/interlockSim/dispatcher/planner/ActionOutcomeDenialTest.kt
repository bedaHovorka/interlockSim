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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.ActionAuthor
import cz.vutbr.fit.interlockSim.dispatcher.bareDenial
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * [ActionOutcome] carries one typed [Denial] (#1463 Q3, KTL 7; Issue #1464 PR-B): a pre-check denial only on a
 * validator rejection, a commit denial only on an apply failure, and the legacy codes are views of it.
 */
@DisplayName("ActionOutcome carries a typed denial (Issue #1464)")
class ActionOutcomeDenialTest {
	private val authored = AuthoredAction(ActionAuthor.LLM, "test", "RequestRoute", 1L)

	@Test
	fun `a commit denial is an apply failure and its legacy code`() {
		val denial = Denial.Plain(DenialCode.ORIGIN_NOT_CONTIGUOUS, "not contiguous", alternatives = listOf("S1"))

		val outcome = ActionOutcome(ActionPhase.APPLIED_THEN_FAILED, denial, authored)

		assertThat(outcome.applyFailure).isEqualTo(ApplyFailureCode.ORIGIN_NOT_CONTIGUOUS)
		assertThat(outcome.rejection).isNull()
		assertThat(outcome.denial).isEqualTo(denial)
	}

	@Test
	fun `a pre-check denial is a rejection and its legacy code`() {
		val outcome =
			ActionOutcome(
				ActionPhase.REJECTED_BY_VALIDATOR,
				Denial.Plain(DenialCode.UNKNOWN_ENDPOINT, "no such endpoint"),
				authored
			)

		assertThat(outcome.rejection).isEqualTo(RejectionCode.UNKNOWN_ENDPOINT)
		assertThat(outcome.applyFailure).isNull()
	}

	@Test
	fun `a commit code new in 1464 has no legacy apply failure`() {
		val outcome =
			ActionOutcome(
				ActionPhase.APPLIED_THEN_FAILED,
				Denial.Plain(DenialCode.UNRESOLVED_TRAIN, "Unknown train 'T9'"),
				authored
			)

		assertThat(outcome.applyFailure).isNull()
		assertThat(outcome.denial?.code).isEqualTo(DenialCode.UNRESOLVED_TRAIN)
	}

	@Test
	fun `a pre-check denial on an apply failure is refused`() {
		assertFailure {
			ActionOutcome(ActionPhase.APPLIED_THEN_FAILED, Denial.Plain(DenialCode.NO_FREE_PATH, "x"), authored)
		}.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `a commit denial on a validator rejection is refused`() {
		assertFailure {
			ActionOutcome(ActionPhase.REJECTED_BY_VALIDATOR, Denial.Plain(DenialCode.DROPPED_INVALID, "x"), authored)
		}.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `a denial on an applied action is refused`() {
		assertFailure {
			ActionOutcome(ActionPhase.APPLIED, Denial.Plain(DenialCode.DROPPED_INVALID, "x"), authored)
		}.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun `the legacy constructor builds the bare denial of its code`() {
		val outcome = ActionOutcome(ActionPhase.APPLIED_THEN_FAILED, null, ApplyFailureCode.ALL_PATHS_BLOCKED, authored)

		assertThat(outcome.denial).isEqualTo(DenialCode.ALL_PATHS_BLOCKED.bareDenial())
		assertThat(outcome.applyFailure).isEqualTo(ApplyFailureCode.ALL_PATHS_BLOCKED)
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(DenialCode::class, names = ["STALE_SNAPSHOT", "PRECONDITION_CHANGED"], mode = EnumSource.Mode.EXCLUDE)
	fun `a bare denial has its code and the code name as detail`(code: DenialCode) {
		val denial = code.bareDenial()

		assertThat(denial.code).isEqualTo(code)
		assertThat(denial.detail).isEqualTo(code.name)
	}
}
