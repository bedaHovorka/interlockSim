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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import kotlin.test.Test

/**
 * Unit tests for the SP2b.1 hold (Issue #556 — Goal 10), now the low-level `Hold` (Issue #1483): its
 * construction, properties, and `init` validation. The decision-side rationale cases retired with the decision
 * type (Issue #1634).
 *
 * @since Issue #556 (SP2b.1 — Goal 10); rationale changed to List in Issue #560 (SP2b.5)
 */
class DispatchDecisionSp2b1Test {
	// ── The low-level hold (was HoldTrain; Issue #1483) ───────────────────────

	// Issue #1483 (ADR part 2 §2.5): the hold decision `HoldTrain` is retired; its construction and validation
	// cases now pin the low-level hold `Hold(train, AtSimTime(t_D + d))` that replaces it. The decision's
	// rationale has no low-level twin: a low-level command carries its author instead.

	/** Hold is constructed with the train and an AtSimTime release */
	@Test
	fun holdTrain_basicConstruction() {
		val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		assertThat(hold.train).isEqualTo("Train-1")
		assertThat(hold.release).isEqualTo(HoldRelease.AtSimTime(30.0))
	}

	/** Hold without an author is unattributed */
	@Test
	fun holdTrain_defaultRationaleIsEmpty() {
		val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), null, 0L)
		assertThat(hold.author).isNull()
	}

	/** Hold with an author stores the author */
	@Test
	fun holdTrain_withRationale_rationaleStored() {
		val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(45.0), ActionAuthor.RULE_BASED, 0L)
		assertThat(hold.author).isEqualTo(ActionAuthor.RULE_BASED)
	}

	/** Hold validation: blank train throws IllegalArgumentException */
	@Test
	fun holdTrain_blankTrainId_throws() {
		assertFailure {
			LowLevelCommand.Hold("", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		}.isInstanceOf<IllegalArgumentException>()
	}

	/** Hold validation: whitespace-only train throws IllegalArgumentException */
	@Test
	fun holdTrain_whitespaceTrainId_throws() {
		assertFailure {
			LowLevelCommand.Hold("   ", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		}.isInstanceOf<IllegalArgumentException>()
	}

	/** AtSimTime validation: a time that is not a number throws IllegalArgumentException */
	@Test
	fun holdTrain_zeroDuration_throws() {
		assertFailure {
			HoldRelease.AtSimTime(Double.NaN)
		}.isInstanceOf<IllegalArgumentException>()
	}

	/** AtSimTime validation: a negative time throws IllegalArgumentException */
	@Test
	fun holdTrain_negativeDuration_throws() {
		assertFailure {
			HoldRelease.AtSimTime(-1.0)
		}.isInstanceOf<IllegalArgumentException>()
	}

	/** Hold equality: two instances with same properties are equal */
	@Test
	fun holdTrain_dataClassEquality() {
		val a = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		val b = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		assertThat(a).isEqualTo(b)
	}

	// ── rationale property on existing subtypes ────────────────────────────────
}
