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
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import org.junit.jupiter.api.Test

/**
 * Pins the names the agent stack gives every [HighLevelCommand] (Issue #1634, converted from the kind table of
 * Issue #969): the decision kind the run record names it by ([recordedKind]), the command type the model reads
 * ([commandTypeName]), the train it names ([extractTrainId]), its [subject] and whether it belongs to the V1 decision
 * family ([isDecisionFamily]).
 *
 * The V1 rows are the wire names of the retired decision type, value for value: types are renamed, wire names are
 * not (traffic-simulation-expert ruling), so every recorded stream and every run JSON keeps its keys. The
 * by-train release stays `ReleaseRoute` / `cancel_route`, a quiet tick `NoAction` / `no_action`.
 */
class CommandWireNamesTest {
	private data class Row(
		val command: HighLevelCommand,
		val recordedKind: String,
		val commandType: String,
		val trainId: String,
		val decisionFamily: Boolean
	)

	private val rows =
		listOf(
			Row(HighLevelCommand.ApproveTrain("T-1"), "ApproveTrain", "approve_train", "T-1", true),
			Row(HighLevelCommand.ReservePath("T-2", "zA", "InOut-B"), "ReservePath", "reserve_path", "T-2", true),
			Row(HighLevelCommand.NoOp(), "NoAction", "no_action", "", true),
			Row(HighLevelCommand.CancelTrainRoutes("T-5"), "ReleaseRoute", "cancel_route", "T-5", true),
			Row(HighLevelCommand.RequestRoute("T-6", "zA", "InOut-B"), "RequestRoute", "request_route", "T-6", true),
			Row(HighLevelCommand.SetRoute("T-7", "B"), "SetRoute", "set_route", "T-7", false),
			Row(HighLevelCommand.Reroute("T-8", "B"), "Reroute", "reroute", "T-8", false),
			Row(HighLevelCommand.CancelRoute("R1"), "CancelRoute", "cancel_route", "", false),
			Row(HighLevelCommand.RenewRoute("R2"), "RenewRoute", "renew_route", "", false),
			Row(HighLevelCommand.HoldTrain("T-9", "T-10", "S1"), "HoldTrain", "hold_train", "T-9", false),
			Row(HighLevelCommand.ReleaseHold("T-11"), "ReleaseHold", "release_hold", "T-11", false)
		)

	/** One command per subtype, for the sealed-coverage tripwire [CommandWireNamesCoverageTest]. */
	internal fun samples(): List<HighLevelCommand> = rows.map { it.command }

	@Test
	fun `every command is recorded under its wire kind`() {
		rows.forEach { assertThat(it.command.recordedKind(), "kind of ${it.command}").isEqualTo(it.recordedKind) }
	}

	@Test
	fun `every command reports the command type the model reads`() {
		rows.forEach { assertThat(it.command.commandTypeName(), "type of ${it.command}").isEqualTo(it.commandType) }
	}

	@Test
	fun `every command names its train`() {
		rows.forEach { assertThat(it.command.extractTrainId(), "train of ${it.command}").isEqualTo(it.trainId) }
	}

	@Test
	fun `the V1 rows are the decision family`() {
		rows.forEach {
			assertThat(it.command.isDecisionFamily(), "family of ${it.command}").isEqualTo(it.decisionFamily)
		}
	}

	@Test
	fun `a route request and a hop carry their endpoints in the subject`() {
		assertThat(HighLevelCommand.RequestRoute("T-6", "zA", "InOut-B").subject())
			.isEqualTo(ActionSubject("request_route", "T-6", "zA", "InOut-B"))
		assertThat(HighLevelCommand.ReservePath("T-2", "zA", "doB1").subject())
			.isEqualTo(ActionSubject("reserve_path", "T-2", "zA", "doB1"))
		assertThat(HighLevelCommand.NoOp().subject()).isEqualTo(ActionSubject("no_action", ""))
	}

	/**
	 * Issue #1483 (ADR part 2 §2.5): the hold is no decision of the V1 family; `hold_train` is the V2 tool's name.
	 */
	@Test
	fun `the hold is a V2 command and not of the decision family`() {
		assertThat(HighLevelCommand.HoldTrain("T-3", "T-4", "S1").isDecisionFamily()).isFalse()
		assertThat(HighLevelCommand.ApproveTrain("T-3").isDecisionFamily()).isTrue()
	}
}
