/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572): one outcome per routed parent of several commands.
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.containsExactlyInAnyOrder
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * [ParentOutcomeTally] and [changedBy] of Issue #1572: a routed parent of several low-level commands is reported
 * once, after its last part, with the first refusal in drain order or with what each carried-out part changed, read
 * from the part's success stamp.
 */
@DisplayName("One outcome per routed parent of several commands (Issue #1572)")
class ParentOutcomeTallyTest {
	private val author = ActionAuthor.LLM

	private fun parent(train: String = "T1"): RoutedDecision =
		RoutedDecision(
			HighLevelCommand.ApproveTrain(train),
			CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, author, "")
		)

	private fun commit(
		command: LowLevelCommand,
		result: CommitResult
	): CommandCommit = CommandCommit(1L, 0L, 0L, 1L, command, result)

	private val refusal = Denial.Plain(DenialCode.DROPPED_INVALID, "refused part")

	@Test
	fun `a parent is reported once after its last part with what each part changed`() {
		val tally = ParentOutcomeTally()
		val parent = parent()
		val admit = LowLevelCommand.AdmitTrain("T1", author, 0L)
		val hold = LowLevelCommand.Hold("T1", HoldRelease.OnRelease, author, 0L)

		assertThat(tally.gateOpen(parent, 2) { true }).isTrue()
		assertThat(tally.note(parent, 2, commit(admit, CommitResult.Admitted))).isNull()
		val report = tally.note(parent, 2, commit(hold, CommitResult.Held))

		assertThat(report).isNotNull().prop(ParentReport::parent).isSameInstanceAs(parent)
		assertThat(checkNotNull(report).denial).isNull()
		assertThat(report.stillChanged).containsExactly("train T1 admitted", "train T1 held")
		assertThat(report.gateDropped).isFalse()
		assertThat(tally.unfinished()).isEmpty()
	}

	@Test
	fun `the gate is asked once per parent and its answer is kept for the other parts`() {
		val tally = ParentOutcomeTally()
		val parent = parent()
		var asked = 0

		assertThat(tally.gateOpen(parent, 2) { asked++ == 0 && false }).isFalse()
		assertThat(tally.gateOpen(parent, 2) { error("the gate must not be asked twice") }).isFalse()
		assertThat(asked).isEqualTo(1)
	}

	@Test
	fun `a release that left the network unchanged names nothing in the parent report`() {
		val tally = ParentOutcomeTally()
		val parent = parent()
		val release = LowLevelCommand.ReleaseRoute("R1", author, 0L)

		assertThat(tally.gateOpen(parent, 2) { true }).isTrue()
		val unchanged =
			CommitResult.RouteReleased(RouteRelease(anyReleased = true, deferredBlockIds = emptyList(), changedState = false))

		assertThat(tally.note(parent, 2, commit(release, unchanged))).isNull()
		val report =
			tally.note(
				parent,
				2,
				commit(LowLevelCommand.Hold("T1", HoldRelease.OnRelease, author, 0L), CommitResult.Held)
			)

		val stillChanged = checkNotNull(report).stillChanged
		assertThat(stillChanged, name = "the unchanged release names nothing").containsExactly("train T1 held")
	}

	@Test
	fun `a parent the gate dropped reports no refusal and nothing changed`() {
		val tally = ParentOutcomeTally()
		val parent = parent()
		val admit = LowLevelCommand.AdmitTrain("T1", author, 0L)
		tally.gateOpen(parent, 1) { false }

		val report = checkNotNull(tally.note(parent, 1, commit(admit, CommitResult.Refused(refusal))))

		assertThat(report.gateDropped).isTrue()
		assertThat(report.denial).isNull()
		assertThat(report.stillChanged).isEmpty()
	}

	@Test
	fun `the first refusal in drain order is the parent's denial and later carried parts still count`() {
		val tally = ParentOutcomeTally()
		val parent = parent()
		val second = Denial.Plain(DenialCode.DROPPED_INVALID, "second refusal")
		val admit = LowLevelCommand.AdmitTrain("T1", author, 0L)

		tally.note(parent, 3, commit(admit, CommitResult.Refused(refusal)))
		tally.note(parent, 3, commit(admit, CommitResult.NotCarried(second)))
		val report = checkNotNull(tally.note(parent, 3, commit(admit, CommitResult.Admitted)))

		assertThat(report.denial).isEqualTo(refusal)
		assertThat(report.stillChanged).containsExactly("train T1 admitted")
	}

	@Test
	fun `a parent whose parts did not all reach the drain is handed back as cut short`() {
		val tally = ParentOutcomeTally()
		val cut = parent("T1")
		val refused = parent("T2")
		tally.note(cut, 3, commit(LowLevelCommand.AdmitTrain("T1", author, 0L), CommitResult.Admitted))
		tally.note(refused, 2, commit(LowLevelCommand.AdmitTrain("T2", author, 0L), CommitResult.Refused(refusal)))

		// The open parents are kept by identity, in no particular order.
		val reports = tally.unfinished().associateBy { it.parent.decision }

		assertThat(reports.keys).containsExactlyInAnyOrder(cut.decision, refused.decision)
		assertThat(checkNotNull(reports[cut.decision]).denial)
			.isEqualTo(
				Denial.Plain(DenialCode.DROPPED_INVALID, "2 of 3 part(s) of the command never reached the drain")
			)
		assertThat(checkNotNull(reports[refused.decision]).denial).isEqualTo(refusal)
		assertThat(tally.unfinished()).isEmpty()
	}

	@Test
	fun `a release names the route or the train and the blocks it kept`() {
		val freed = CommitResult.RouteReleased(RouteRelease(anyReleased = true, deferredBlockIds = emptyList()))
		val kept = CommitResult.RouteReleased(RouteRelease(anyReleased = true, deferredBlockIds = listOf("b1", "b2")))
		val nothing = CommitResult.RouteReleased(RouteRelease(anyReleased = false, deferredBlockIds = emptyList()))
		val byId = LowLevelCommand.ReleaseRoute("R7", author, 0L)
		val byTrain = LowLevelCommand.ReleaseTrainRoutes("T1", author, 0L)
		val other = LowLevelCommand.RenewRoute("R7", author, 0L)

		assertThat(changedBy(byId, freed)).isEqualTo("route R7 released")
		assertThat(changedBy(byId, kept)).isEqualTo("route R7 released, blocks b1, b2 kept")
		assertThat(changedBy(byTrain, freed)).isEqualTo("routes of train T1 released")
		assertThat(changedBy(other, freed)).isEqualTo("RenewRoute released")
		assertThat(changedBy(byId, nothing)).isNull()
	}

	@Test
	fun `a reserved route request names the route and a refused one changed nothing`() {
		val reserved = CommitResult.RouteRequested(RouteRequestResult.Reserved("T1", 3))
		val denied = CommitResult.RouteRequested(RouteRequestResult.UnknownTrain("T1"))
		val setRoute = LowLevelCommand.SetRoute("T1", "A", "B", null, null, author = author, parentSeq = 0L)
		val request = LowLevelCommand.RequestTrainRoute("T1", "A", "C", author, 0L)

		assertThat(changedBy(setRoute, reserved)).isEqualTo("route A -> B of train T1 set")
		assertThat(changedBy(request, reserved)).isEqualTo("route A -> C of train T1 set")
		assertThat(changedBy(LowLevelCommand.AdmitTrain("T1", author, 0L), reserved)).isEqualTo("AdmitTrain set")
		assertThat(changedBy(setRoute, denied)).isNull()
	}

	@Test
	fun `a done stamp names the switch the hold release or the renewed route`() {
		val switch = LowLevelCommand.SetSwitch("sw1", RailSwitch.Conf.MAIN, author, 0L)

		assertThat(changedBy(switch, CommitResult.Done)).isEqualTo("switch sw1 set to ${RailSwitch.Conf.MAIN}")
		assertThat(changedBy(LowLevelCommand.ReleaseHold("T1", author, 0L), CommitResult.Done))
			.isEqualTo("hold of train T1 released")
		assertThat(changedBy(LowLevelCommand.RenewRoute("R7", author, 0L), CommitResult.Done))
			.isEqualTo("route R7 renewed")
		assertThat(changedBy(LowLevelCommand.AdmitTrain("T1", author, 0L), CommitResult.Done))
			.isEqualTo("AdmitTrain carried out")
	}

	@Test
	fun `admit and hold stamps name the train of every command that has one`() {
		val emergency = LowLevelCommand.EmergencyHold("T3", author, 0L)
		val hold = LowLevelCommand.Hold("T2", HoldRelease.OnRelease, author, 0L)

		assertThat(changedBy(hold, CommitResult.Held)).isEqualTo("train T2 held")
		assertThat(changedBy(emergency, CommitResult.Held)).isEqualTo("train T3 held")
		assertThat(changedBy(LowLevelCommand.RenewRoute("R7", author, 0L), CommitResult.Admitted))
			.isEqualTo("train RenewRoute admitted")
	}

	@Test
	fun `stamps that changed nothing report nothing`() {
		val admit = LowLevelCommand.AdmitTrain("T1", author, 0L)

		assertThat(changedBy(admit, CommitResult.NoTrainLifecyclePort)).isNull()
		assertThat(changedBy(admit, CommitResult.Refused(refusal))).isNull()
		assertThat(changedBy(admit, CommitResult.NotCarried(refusal))).isNull()
	}
}
