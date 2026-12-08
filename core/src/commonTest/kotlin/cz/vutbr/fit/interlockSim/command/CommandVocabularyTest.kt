/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP5.5 (#1478): the high-level and the low-level command vocabulary of the command-model
 * ADR (part 2 §2.4, §2.5, §2.7), and the author set that moved to `:core`.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import kotlin.test.Test

class CommandVocabularyTest {
	/** Exhaustive over [HighLevelCommand]: a new subtype fails to compile here until it is named. */
	private fun toolOf(command: HighLevelCommand): String =
		when (command) {
			is HighLevelCommand.ApproveTrain -> "approve_train"
			is HighLevelCommand.SetRoute -> "set_route"
			is HighLevelCommand.Reroute -> "reroute"
			is HighLevelCommand.CancelRoute -> "cancel_route"
			is HighLevelCommand.RenewRoute -> "renew_route"
			is HighLevelCommand.HoldTrain -> "hold_train"
			is HighLevelCommand.ReleaseHold -> "release_hold"
			is HighLevelCommand.NoOp -> "no_op"
			is HighLevelCommand.RequestRoute -> "V1 request_route"
			is HighLevelCommand.CancelTrainRoutes -> "V1 cancel_route"
			is HighLevelCommand.ReservePath -> "inline reserve_path"
			is HighLevelCommand.HoldFor -> "transitional timed hold"
		}

	/** Exhaustive over [LowLevelCommand]. */
	private fun nameOf(command: LowLevelCommand): String =
		when (command) {
			is LowLevelCommand.SetRoute -> "SetRoute"
			is LowLevelCommand.ReleaseRoute -> "ReleaseRoute"
			is LowLevelCommand.ReleaseTrainRoutes -> "ReleaseTrainRoutes"
			is LowLevelCommand.RequestTrainRoute -> "RequestTrainRoute"
			is LowLevelCommand.RenewRoute -> "RenewRoute"
			is LowLevelCommand.AdmitTrain -> "AdmitTrain"
			is LowLevelCommand.Hold -> "Hold"
			is LowLevelCommand.ReleaseHold -> "ReleaseHold"
			is LowLevelCommand.SetSwitch -> "SetSwitch"
			is LowLevelCommand.EmergencyCancel -> "EmergencyCancel"
			is LowLevelCommand.EmergencyHold -> "EmergencyHold"
		}

	private val author = ActionAuthor.LLM

	private val everyLowLevelCommand: List<LowLevelCommand> =
		listOf(
			LowLevelCommand.SetRoute("T1", "S1", "S2", "S1-S2", precondition = null, author = author, parentSeq = 0L),
			LowLevelCommand.ReleaseRoute("R1", author, 0L),
			LowLevelCommand.ReleaseTrainRoutes("T1", author, 0L),
			LowLevelCommand.RequestTrainRoute("T1", "S1", "S2", author, 0L),
			LowLevelCommand.RenewRoute("R1", author, 0L),
			LowLevelCommand.AdmitTrain("T1", author, 0L),
			LowLevelCommand.Hold("T1", HoldRelease.OnRelease, author, 0L),
			LowLevelCommand.ReleaseHold("T1", author, 0L),
			LowLevelCommand.SetSwitch("v1", RailSwitch.Conf.MAIN, ActionAuthor.OPERATOR, 0L),
			LowLevelCommand.EmergencyCancel("R1", author, 0L),
			LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L)
		)

	@Test
	fun `the high-level vocabulary is the eight V2 tools plus the two V1-only commands and the inline hop`() {
		val commands =
			listOf(
				HighLevelCommand.ApproveTrain("T1"),
				HighLevelCommand.SetRoute("T1", "k5"),
				HighLevelCommand.Reroute("T1", "k3", via = "S1-S3"),
				HighLevelCommand.CancelRoute("R17"),
				HighLevelCommand.RenewRoute("R17"),
				HighLevelCommand.HoldTrain("T5", forTrain = "T3", clearOf = "S12"),
				HighLevelCommand.ReleaseHold("T5"),
				HighLevelCommand.NoOp(),
				HighLevelCommand.RequestRoute("T1", "zB", "doA1"),
				HighLevelCommand.CancelTrainRoutes("T1"),
				HighLevelCommand.ReservePath("T1", "zB", "doA1")
			)

		assertThat(commands.map(::toolOf)).containsExactly(
			"approve_train",
			"set_route",
			"reroute",
			"cancel_route",
			"renew_route",
			"hold_train",
			"release_hold",
			"no_op",
			"V1 request_route",
			"V1 cancel_route",
			"inline reserve_path"
		)
	}

	@Test
	fun `the optional tool arguments default to absent`() {
		assertThat(HighLevelCommand.SetRoute("T1", "k5").via).isNull()
		assertThat(HighLevelCommand.Reroute("T1", "k5").via).isNull()
		assertThat(HighLevelCommand.CancelRoute("R17").emergency).isFalse()
		assertThat(HighLevelCommand.NoOp().reason).isNull()
	}

	@Test
	fun `the low-level vocabulary is the eleven commands of ADR part 2 section 2-4`() {
		assertThat(everyLowLevelCommand.map(::nameOf)).containsExactly(
			"SetRoute",
			"ReleaseRoute",
			"ReleaseTrainRoutes",
			"RequestTrainRoute",
			"RenewRoute",
			"AdmitTrain",
			"Hold",
			"ReleaseHold",
			"SetSwitch",
			"EmergencyCancel",
			"EmergencyHold"
		)
	}

	@Test
	fun `only the emergency cancel and the emergency hold are restricting`() {
		assertThat(everyLowLevelCommand.filterIsInstance<LowLevelCommand.Restricting>().map(::nameOf))
			.containsExactly("EmergencyCancel", "EmergencyHold")
	}

	@Test
	fun `a low-level command keeps its author and the position of its high-level parent`() {
		val command = LowLevelCommand.AdmitTrain("T1", ActionAuthor.RULE_BASED, parentSeq = 3L)

		assertThat(command.author).isEqualTo(ActionAuthor.RULE_BASED)
		assertThat(command.parentSeq).isEqualTo(3L)
	}

	@Test
	fun `only the translation of a ReservePath counts a block transition so the flag defaults to false`() {
		val setRoute = LowLevelCommand.SetRoute("T1", "S1", "S2", "S1-S2", null, author = author, parentSeq = 0L)

		assertThat(setRoute.countsBlockTransition).isFalse()
		assertThat(setRoute.copy(countsBlockTransition = true).countsBlockTransition).isTrue()
	}

	@Test
	fun `a hold is released after a train clears a point or at a simulated time or only on release or after a duration`() {
		val releases: List<HoldRelease> =
			listOf(
				HoldRelease.AfterTrainClears(trainId = "T3", clearOfName = "S12"),
				HoldRelease.AtSimTime(simTime = 120.0),
				HoldRelease.OnRelease,
				HoldRelease.ForDuration(seconds = 30.0)
			)

		assertThat(
			releases.map {
				when (it) {
					is HoldRelease.AfterTrainClears -> "after ${it.trainId} clears ${it.clearOfName}"
					is HoldRelease.AtSimTime -> "at ${it.simTime}"
					HoldRelease.OnRelease -> "on release"
					is HoldRelease.ForDuration -> "for ${it.seconds} s"
				}
			}
		).containsExactly("after T3 clears S12", "at 120.0", "on release", "for 30.0 s")
	}

	@Test
	fun `the author set keeps its names and their order so the run JSON does not change`() {
		assertThat(ActionAuthor.entries.map { it.name }).containsExactly(
			"LLM",
			"TIMEOUT_NOOP",
			"RULE_BASED",
			"RULE_FALLBACK",
			"SAFETY_NET",
			"OPERATOR",
			"EXPIRY",
			"ORPHAN_SWEEP",
			"EMERGENCY_SYSTEM",
			"WATCHDOG"
		)
	}
}
