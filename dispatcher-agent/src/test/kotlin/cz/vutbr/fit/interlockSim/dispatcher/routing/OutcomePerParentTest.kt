/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572, ruling R37 Q1): one outcome per parent decision on the routed drain.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.each
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.prop
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * A parent decision whose translation has several low-level commands (a V2 `reroute` is `ReleaseRoute` +
 * `SetRoute`) gets one outcome, not one per command (Issue #1572, ruling R37 Q1): the mode gate runs once for the
 * parent (SEMI_AUTO was decided at post time, Issue #1619 ruling F1, so the drain does not gate it again), every part is carried out and stamped on its own, and the parent is reported
 * once, with one action outcome and one [AppliedOutcome.ParentOutcome]. It reads "applied" only if every part was
 * carried out; otherwise it carries the first refusal in drain order and names what its carried-out parts still
 * changed, from their success stamps.
 *
 * Every V1 decision translates to one command, so no production producer sends such a parent before SP11; the
 * parents here carry hand-made parts.
 */
class OutcomePerParentTest {
	private val fixture = RoutedDrainFixture()
	private val channel = AppliedOutcomeChannel()
	private val admitted = mutableListOf<String>()

	private fun applier(
		actuator: NetworkActuatorPort = mockk(relaxed = true),
		mode: DispatcherMode? = null,
		activeTrainCountProvider: (() -> Int)? = null,
		maxConcurrentTrains: Int = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS
	) = DispatchDecisionApplier(
		queue = DirectDecisionHandOff(),
		networkActuator = actuator,
		onApproveTrain = admitting { admitted += it },
		activeTrainCountProvider = activeTrainCountProvider,
		maxConcurrentTrains = maxConcurrentTrains,
		modeState = mode?.let { DispatcherModeState(it) },
		outcomeSink = channel,
		actionOutcomeSink = { fixture.actionOutcomes += it },
		snapshotSource = fixture::published,
		routed = fixture.pipeline,
		routeTable = RouteTable.EMPTY
	)

	private fun admit(train: String) = LowLevelCommand.AdmitTrain(train, ActionAuthor.LLM, 0L)

	private fun parentOutcomes() = channel.drainSince(0L).filterIsInstance<AppliedOutcome.ParentOutcome>()

	@Test
	fun `a parent with two routed commands is reported once as applied, ungated at the drain in SEMI_AUTO`() {
		val applier = applier(mode = DispatcherMode.SEMI_AUTO)
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T1"))
		fixture.post(admit("T1") to parent, admit("T2") to parent)

		fixture.drain(applier)

		assertThat(admitted, name = "admissions").containsExactly("T1", "T2")
		assertThat(fixture.results(), name = "stamps").containsExactly(CommitResult.Admitted, CommitResult.Admitted)
		assertThat(fixture.actionOutcomes.map { it.phase to it.denial }, name = "action outcomes")
			.containsExactly(ActionPhase.APPLIED to null)
		assertThat(parentOutcomes().map { Triple(it.applied, it.denial, it.stillChanged) }, name = "outcome lines")
			.containsExactly(Triple(true, null, listOf("train T1 admitted", "train T2 admitted")))
	}

	@Test
	fun `a parent carries the first refusal in drain order and names every part that was carried out`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R9") } returns
					RouteRelease(
						anyReleased = false,
						deferredBlockIds = emptyList(),
						refused = Denial.Plain(DenialCode.RELEASE_REFUSED, "train on the route")
					)
			}
		val applier = applier(actuator)
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T1"))
		fixture.post(
			admit("T1") to parent,
			LowLevelCommand.SetSwitch("vA", RailSwitch.Conf.BRANCH, ActionAuthor.LLM, 0L) to parent,
			admit("T2") to parent,
			LowLevelCommand.ReleaseRoute("R9", ActionAuthor.LLM, 0L) to parent
		)

		fixture.drain(applier)

		assertThat(fixture.actionOutcomes.map { it.phase to it.denial?.code }, name = "action outcomes")
			.containsExactly(ActionPhase.APPLIED_THEN_FAILED to DenialCode.CONFLICT)
		assertThat(parentOutcomes().map { Triple(it.applied, it.denial?.code, it.stillChanged) }, name = "outcome lines")
			.containsExactly(Triple(false, DenialCode.CONFLICT, listOf("train T1 admitted", "train T2 admitted")))
	}

	@Test
	fun `a reroute whose cancellation is deferred carries the replacement and reports one outcome naming both`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns RouteRelease(anyReleased = true, deferredBlockIds = listOf("b1"))
				every { requestRoute("T1", "A", "B") } returns RouteRequestResult.Reserved("T1", 1)
			}
		val applier = applier(actuator)
		val parent = fixture.parent(HighLevelCommand.RequestRoute("T1", "A", "B"))
		fixture.post(
			LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L) to parent,
			LowLevelCommand.SetRoute(
				train = "T1",
				fromName = "A",
				toName = "B",
				routeKey = null,
				precondition = null,
				afterReleaseOf = "R1",
				author = ActionAuthor.LLM,
				parentSeq = 0L
			) to parent
		)

		fixture.drain(applier)

		// Issue #1639: a release deferred in the approach lock no longer holds the replacement back.
		assertThat(fixture.results().last(), name = "replacement stamp").isInstanceOf(CommitResult.RouteRequested::class)
		assertThat(fixture.actionOutcomes.map { it.denial }, name = "action outcomes").containsExactly(null)
		assertThat(parentOutcomes().single().stillChanged.first(), name = "outcome line")
			.isEqualTo("route R1 released, blocks b1 kept")
	}

	@Test
	fun `a second admission part is refused at the live cap and the parent carries the cap denial`() {
		val applier = applier(activeTrainCountProvider = { admitted.size }, maxConcurrentTrains = 1)
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T1"))
		fixture.post(admit("T1") to parent, admit("T2") to parent)

		fixture.drain(applier)

		assertThat(admitted, name = "admissions").containsExactly("T1")
		assertThat(fixture.results().last(), name = "the capped part's stamp")
			.isInstanceOf(CommitResult.Refused::class)
			.prop(CommitResult.Refused::denial)
			.prop("code") { it.code }
			.isEqualTo(DenialCode.CAP_EXCEEDED_APPLY)
		assertThat(parentOutcomes().map { Triple(it.applied, it.denial?.code, it.stillChanged) }, name = "outcome lines")
			.containsExactly(Triple(false, DenialCode.CAP_EXCEEDED_APPLY, listOf("train T1 admitted")))
	}

	@Test
	fun `a parent the MANUAL mode drops is stamped NotCarried part by part and reported nowhere`() {
		val applier = applier(mode = DispatcherMode.MANUAL)
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T1"))
		fixture.post(admit("T1") to parent, admit("T2") to parent)

		fixture.drain(applier)

		assertThat(admitted, name = "admissions").isEmpty()
		assertThat(fixture.results(), name = "stamps").each { it.isInstanceOf(CommitResult.NotCarried::class) }
		assertThat(fixture.actionOutcomes, name = "action outcomes").isEmpty()
		assertThat(channel.drainSince(0L), name = "outcome lines").isEmpty()
	}

	@Test
	fun `a stale batch reports its parent once`() {
		val applier = applier()
		val parent = fixture.parent(HighLevelCommand.ApproveTrain("T1"))
		fixture.post(admit("T1") to parent, admit("T2") to parent)

		fixture.drain(applier, steps = 3)

		assertThat(admitted, name = "admissions").isEmpty()
		assertThat(fixture.actionOutcomes.map { it.denial?.code }, name = "action outcomes")
			.containsExactly(DenialCode.STALE_SNAPSHOT)
		assertThat(parentOutcomes(), name = "outcome lines")
			.single()
			.transform { it.applied to it.denial?.code }
			.isEqualTo(false to DenialCode.STALE_SNAPSHOT)
	}

	@Test
	fun `every parent of a drain is reported exactly once, a parent cut short included`() {
		val actuator = mockk<NetworkActuatorPort>(relaxed = true)
		val applier = applier(actuator)
		val whole = fixture.parent(HighLevelCommand.ApproveTrain("T1"), reason = "whole")
		val single = fixture.parent(HighLevelCommand.ApproveTrain("T3"), reason = "single")
		val refused = fixture.parent(HighLevelCommand.ApproveTrain("T4"), reason = "refused")
		val cut = fixture.parent(HighLevelCommand.ApproveTrain("T6"), reason = "cut")
		// The cut parent has a third part that never reaches the drain: registered, never posted.
		fixture.pipeline.ledger.register(admit("T8"), cut)
		fixture.post(
			admit("T1") to whole,
			admit("T2") to whole,
			admit("T3") to single,
			admit("T4") to refused,
			LowLevelCommand.SetSwitch("vA", RailSwitch.Conf.BRANCH, ActionAuthor.LLM, 0L) to refused,
			admit("T6") to cut,
			admit("T7") to cut
		)

		fixture.drain(applier)

		assertThat(fixture.actionOutcomes.map { it.authored.reason to it.denial?.code }, name = "reports")
			.containsExactly(
				"whole" to null,
				"single" to null,
				"refused" to DenialCode.CONFLICT,
				"cut" to DenialCode.DROPPED_INVALID
			)
		assertThat(parentOutcomes().filter { it.trainId == "T6" }, name = "the cut parent's line")
			.single()
			.transform { it.applied to it.stillChanged }
			.isEqualTo(false to listOf("train T6 admitted", "train T7 admitted"))
	}
}
