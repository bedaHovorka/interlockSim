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
	// Issue #1483 (ADR part 2 §2.5): the hold decision `HoldTrain` is retired; its construction and validation
	// cases now pin the low-level hold `Hold(train, AtSimTime(t_D + d))` that replaces it. The decision's
	// rationale has no low-level twin: a low-level command carries its author instead.

	@Test
	fun hold_storesTrainAndAtSimTimeRelease() {
		val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		assertThat(hold.train).isEqualTo("Train-1")
		assertThat(hold.release).isEqualTo(HoldRelease.AtSimTime(30.0))
	}

	@Test
	fun hold_withoutAuthor_isUnattributed() {
		val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), null, 0L)
		assertThat(hold.author).isNull()
	}

	@Test
	fun hold_withAuthor_storesTheAuthor() {
		val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(45.0), ActionAuthor.RULE_BASED, 0L)
		assertThat(hold.author).isEqualTo(ActionAuthor.RULE_BASED)
	}

	@Test
	fun hold_blankTrain_throws() {
		assertFailure {
			LowLevelCommand.Hold("", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		}.isInstanceOf<IllegalArgumentException>()
	}

	@Test
	fun hold_whitespaceTrain_throws() {
		assertFailure {
			LowLevelCommand.Hold("   ", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		}.isInstanceOf<IllegalArgumentException>()
	}

	@Test
	fun atSimTime_notANumber_throws() {
		assertFailure {
			HoldRelease.AtSimTime(Double.NaN)
		}.isInstanceOf<IllegalArgumentException>()
	}

	@Test
	fun atSimTime_negative_throws() {
		assertFailure {
			HoldRelease.AtSimTime(-1.0)
		}.isInstanceOf<IllegalArgumentException>()
	}

	@Test
	fun hold_samePropertiesAreEqual() {
		val a = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		val b = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
		assertThat(a).isEqualTo(b)
	}
}
