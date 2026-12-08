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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [DispatchDecision] subtypes introduced or extended in SP2b.1
 * (Issue #556 — Goal 10): the hold, now the low-level `Hold` (Issue #1483), and the
 * [DispatchDecision.rationale] property on all subtypes.
 *
 * The goal of this class is to verify:
 * 1. The low-level hold's construction, properties, and `init` validation.
 * 2. [DispatchDecision.rationale] is accessible on every subtype (defaults to empty list).
 * 3. Backward compatibility: existing subtypes still construct correctly without `rationale`.
 *
 * @since Issue #556 (SP2b.1 — Goal 10); rationale changed to List in Issue #560 (SP2b.5)
 */
@DisplayName("DispatchDecision — SP2b.1 HoldTrain + rationale (Issue #556)")
@Timeout(10, unit = TimeUnit.SECONDS)
class DispatchDecisionSp2b1Test {
	// ── The low-level hold (was HoldTrain; Issue #1483) ───────────────────────

	/**
	 * Issue #1483 (ADR part 2 §2.5): the hold decision `HoldTrain` is retired; its construction and validation
	 * cases now pin the low-level hold `Hold(train, AtSimTime(t_D + d))` that replaces it. The decision's
	 * rationale has no low-level twin: a low-level command carries its author instead.
	 */
	@Nested
	@DisplayName("Low-level Hold construction and validation")
	inner class HoldTrainConstruction {
		@Test
		@DisplayName("Hold is constructed with the train and an AtSimTime release")
		fun holdTrain_basicConstruction() {
			val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
			assertThat(hold.train).isEqualTo("Train-1")
			assertThat(hold.release).isEqualTo(HoldRelease.AtSimTime(30.0))
		}

		@Test
		@DisplayName("Hold without an author is unattributed")
		fun holdTrain_defaultRationaleIsEmpty() {
			val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), null, 0L)
			assertThat(hold.author).isNull()
		}

		@Test
		@DisplayName("Hold with an author stores the author")
		fun holdTrain_withRationale_rationaleStored() {
			val hold = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(45.0), ActionAuthor.RULE_BASED, 0L)
			assertThat(hold.author).isEqualTo(ActionAuthor.RULE_BASED)
		}

		@Test
		@DisplayName("Hold validation: blank train throws IllegalArgumentException")
		fun holdTrain_blankTrainId_throws() {
			assertFailure {
				LowLevelCommand.Hold("", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
			}.isInstanceOf<IllegalArgumentException>()
		}

		@Test
		@DisplayName("Hold validation: whitespace-only train throws IllegalArgumentException")
		fun holdTrain_whitespaceTrainId_throws() {
			assertFailure {
				LowLevelCommand.Hold("   ", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
			}.isInstanceOf<IllegalArgumentException>()
		}

		@Test
		@DisplayName("AtSimTime validation: a time that is not a number throws IllegalArgumentException")
		fun holdTrain_zeroDuration_throws() {
			assertFailure {
				HoldRelease.AtSimTime(Double.NaN)
			}.isInstanceOf<IllegalArgumentException>()
		}

		@Test
		@DisplayName("AtSimTime validation: a negative time throws IllegalArgumentException")
		fun holdTrain_negativeDuration_throws() {
			assertFailure {
				HoldRelease.AtSimTime(-1.0)
			}.isInstanceOf<IllegalArgumentException>()
		}

		@Test
		@DisplayName("Hold equality: two instances with same properties are equal")
		fun holdTrain_dataClassEquality() {
			val a = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
			val b = LowLevelCommand.Hold("Train-1", HoldRelease.AtSimTime(30.0), ActionAuthor.LLM, 0L)
			assertThat(a).isEqualTo(b)
		}
	}

	// ── rationale property on existing subtypes ────────────────────────────────

	@Nested
	@DisplayName("rationale property on existing subtypes (backward compatibility)")
	inner class RationaleOnExistingSubtypes {
		@Test
		@DisplayName("ApproveTrain without rationale has empty rationale list (backward compat)")
		fun approveTrain_defaultRationaleIsEmpty() {
			val decision = DispatchDecision.ApproveTrain("T1")
			assertThat(decision.rationale).isEmpty()
		}

		@Test
		@DisplayName("ApproveTrain with rationale stores the rationale list")
		fun approveTrain_withRationale_rationaleStored() {
			val decision =
				DispatchDecision.ApproveTrain(
					"T1",
					rationale = listOf("Main track free; admitting first queued train")
				)
			assertThat(decision.rationale).isEqualTo(listOf("Main track free; admitting first queued train"))
		}

		@Test
		@DisplayName("NoAction has empty rationale list")
		fun noAction_rationaleIsEmpty() {
			assertThat(DispatchDecision.NoAction.rationale).isEmpty()
		}

		@Test
		@DisplayName("ReservePath has empty rationale list (not LLM-facing)")
		fun reservePath_rationaleIsEmpty() {
			val decision = DispatchDecision.ReservePath("T1", "zA", "nextSep")
			assertThat(decision.rationale).isEmpty()
		}

		@Test
		@DisplayName("SetSignalAspect without rationale has empty rationale list (backward compat)")
		fun setSignalAspect_defaultRationaleIsEmpty() {
			val decision =
				DispatchDecision.SetSignalAspect(
					"zA",
					cz.vutbr.fit.interlockSim.objects.cells.Signal.FREE
				)
			assertThat(decision.rationale).isEmpty()
		}

		@Test
		@DisplayName("SetSwitchPosition without rationale has empty rationale list (backward compat)")
		fun setSwitchPosition_defaultRationaleIsEmpty() {
			val decision =
				DispatchDecision.SetSwitchPosition(
					"vA",
					cz.vutbr.fit.interlockSim.objects.cells.RailSwitch.Conf.MAIN
				)
			assertThat(decision.rationale).isEmpty()
		}

		@Test
		@DisplayName("ReleaseRoute without rationale has empty rationale list (backward compat)")
		fun releaseRoute_defaultRationaleIsEmpty() {
			val decision = DispatchDecision.ReleaseRoute("T1")
			assertThat(decision.rationale).isEmpty()
		}

		@Test
		@DisplayName("RequestRoute without rationale has empty rationale list (backward compat)")
		fun requestRoute_defaultRationaleIsEmpty() {
			val decision = DispatchDecision.RequestRoute("T1", "A", "B")
			assertThat(decision.rationale).isEmpty()
		}

		@Test
		@DisplayName("RequestRoute with rationale stores the rationale list")
		fun requestRoute_withRationale_rationaleStored() {
			val decision =
				DispatchDecision.RequestRoute(
					trainName = "T1",
					fromEndpointName = "A",
					toEndpointName = "B",
					rationale = listOf("Shortest free path from A to B chosen")
				)
			assertThat(decision.rationale).isEqualTo(listOf("Shortest free path from A to B chosen"))
		}
	}
}
