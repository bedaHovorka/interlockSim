/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * Exhaustive-branch coverage for the SP2c.17 (#840) decision-metadata projections
 * [commandTypeName] and [extractTrainId] — top-level `internal` extensions over the sealed
 * [DispatchDecision] type. Since #969 both read the common [DispatchDecision.kind] and
 * [DispatchDecision.trainName] members. This table pins the
 * [cz.vutbr.fit.interlockSim.sim.DispatchDecisionKind] tool names and the train identifier per
 * subtype, so a rename is caught here rather than producing a wrong
 * [cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome.DroppedInvalid] payload.
 *
 * @since Issue #840 (SP2c.17 — correlated async outcome channel)
 */
@DisplayName("DispatchDecision metadata projections — commandTypeName / extractTrainId (#840)")
class DispatchDecisionMetadataTest {
	@DisplayName("commandTypeName() maps every DispatchDecision subtype to its tool name")
	@ParameterizedTest(name = "{0} -> \"{1}\"")
	@MethodSource("commandTypeNameCases")
	fun commandTypeNameMapsEverySubtype(
		decision: DispatchDecision,
		expectedName: String
	) {
		assertThat(decision.commandTypeName()).isEqualTo(expectedName)
	}

	@DisplayName("extractTrainId() maps every DispatchDecision subtype to its train identifier")
	@ParameterizedTest(name = "{0} -> \"{1}\"")
	@MethodSource("extractTrainIdCases")
	fun extractTrainIdMapsEverySubtype(
		decision: DispatchDecision,
		expectedTrainId: String
	) {
		assertThat(decision.extractTrainId()).isEqualTo(expectedTrainId)
	}

	companion object {
		@JvmStatic
		fun commandTypeNameCases(): List<Arguments> =
			decisionsWithExpected().map { (decision, name, _) ->
				Arguments.of(decision, name)
			}

		@JvmStatic
		fun extractTrainIdCases(): List<Arguments> =
			decisionsWithExpected().map { (decision, _, trainId) ->
				Arguments.of(decision, trainId)
			}

		/**
		 * One example of every [DispatchDecision] subtype paired with its expected
		 * [commandTypeName] and [extractTrainId] outputs. A new subtype must implement the
		 * abstract `kind` and `trainName` members; extend this table to keep its mapping pinned.
		 */
		private fun decisionsWithExpected(): List<Triple<DispatchDecision, String, String>> =
			listOf(
				Triple(DispatchDecision.RequestRoute("T-1", "zA", "InOut-B"), "request_route", "T-1"),
				// The LLM speaks `cancel_route` (SP2c.6, Issue #829); the rule engine speaks
				// `ReleaseRoute`. commandTypeName() projects the LLM-facing tool name, so it must
				// return "cancel_route" — not the retired "release_route".
				Triple(DispatchDecision.ReleaseRoute("T-2"), "cancel_route", "T-2"),
				Triple(DispatchDecision.ApproveTrain("T-3"), "approve_train", "T-3"),
				Triple(DispatchDecision.ReservePath("T-4", "zA", "InOut-B"), "reserve_path", "T-4"),
				Triple(DispatchDecision.SetSignalAspect("doA1", Signal.STOP), "set_signal_aspect", ""),
				// A train-attributed SetSignalAspect still reports "" (#969): its trainName is
				// reservation-tracker attribution, and DroppedInvalid.trainId must not change.
				Triple(
					DispatchDecision.SetSignalAspect("doA1", Signal.FREE, trainName = "T-6"),
					"set_signal_aspect",
					""
				),
				Triple(DispatchDecision.SetSwitchPosition("vA", RailSwitch.Conf.MAIN), "set_switch_position", ""),
				Triple(DispatchDecision.NoAction, "no_action", "")
			)
	}

	/**
	 * Issue #1483: the row of the retired hold decision. The hold is the `hold_train` command now; the record
	 * names it with the same command type and train as the decision row did (`hold_train`, `T-5`).
	 */
	@Test
	@DisplayName("the hold_train command is recorded with command type hold_train and its train")
	fun holdIsRecordedAsHoldTrainWithItsTrain() {
		val recorded = HighLevelCommand.HoldTrain("T-5", forTrain = "T-1", clearOf = "B").recordedAs()

		assertThat(recorded?.second?.command).isEqualTo("hold_train")
		assertThat(recorded?.second?.trainId).isEqualTo("T-5")
	}
}
