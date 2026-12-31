/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.single
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejection
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * What the LLM reads in its next cycle message after a SEMI_AUTO row of the routed arm (Issue #1630; #1619 rulings
 * F3, F4): a rejected V2 call (`approve_train` included) gives one "rejected by operator" line, a V2 row past K the
 * `STALE_SNAPSHOT` outcome line, and a rejected V1 decision still publishes no outcome (the V1 text stays byte-equal).
 */
@DisplayName("A V2 SEMI_AUTO row reads as rejected by operator or STALE_SNAPSHOT in the next cycle (Issue #1630)")
@Timeout(20, unit = TimeUnit.SECONDS)
class SemiAutoV2OutcomeLineTest {
	private var tick = 1L
	private val rows = SemiAutoRowHolder()
	private val mode = DispatcherModeState(DispatcherMode.SEMI_AUTO)
	private val pipeline =
		RoutedPipeline(
			snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) },
			routeTable = RouteTable.EMPTY,
			semiAutoRows = rows,
			modeState = mode
		)
	private val published = mutableListOf<AppliedOutcome>()
	private val rejections = mutableListOf<OperatorRejection>()
	private val actuator =
		mockk<NetworkActuatorPort>(relaxed = true) {
			every { releaseRouteById(any()) } returns RouteRelease(anyReleased = true, deferredBlockIds = emptyList())
		}
	private val applier =
		DispatchDecisionApplier(
			queue = DirectDecisionHandOff(),
			networkActuator = actuator,
			onApproveTrain = admitting(),
			modeState = mode,
			semiAutoRows = rows,
			operatorRejectionSink = { rejections += it },
			correlationMap = CommandCorrelationMap(),
			outcomeSink = { published += it },
			snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) },
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)
	private var ids = 0L

	private fun correlation() = CommandCorrelationMap.CommandAndTick(CommandId(++ids), 0L, ActionAuthor.LLM)

	private fun holdCancel(): Long {
		val parent = RoutedDecision(HighLevelCommand.CancelRoute("R7"), correlation())
		val command = LowLevelCommand.ReleaseRoute("R7", ActionAuthor.LLM, 0L)
		pipeline.ledger.register(command, parent)
		return rows.hold(LowLevelBatch(1L, tick, tick, listOf(command)), "row").id
	}

	private fun step() {
		tick++
		applier.onControlStep()
	}

	@Test
	fun `a rejected V2 call publishes one rejected-by-operator line headed by the call`() {
		rows.reject(holdCancel())

		step()

		val outcome = published.single() as AppliedOutcome.OperatorRejected
		assertThat(CommandOutcomeText.lineOf(outcome)).isEqualTo("cancel_route(R7): rejected by operator.")
		assertThat(rejections.map { it.call }).containsExactly("cancel_route(R7)")
	}

	@Test
	fun `a rejected V1 decision publishes no outcome line`() {
		val parent = RoutedDecision(HighLevelCommand.ApproveTrain("T1"), correlation())
		val command = LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L)
		pipeline.ledger.register(command, parent)
		rows.reject(rows.hold(LowLevelBatch(1L, tick, tick, listOf(command)), "row").id)

		step()

		assertThat(published, name = "V1 byte-equal: nothing published").isEmpty()
		assertThat(rejections.map { it.trainId }).containsExactly("T1")
	}

	@Test
	fun `a rejected V2 approve_train publishes one rejected-by-operator line headed by the call`() {
		// approve_train reuses the V1 tool, so its parent carries a V1 decision and the V2 call beside it.
		val parent =
			RoutedDecision(HighLevelCommand.ApproveTrain("T1"), correlation(), v2Call = "approve_train(T1)")
		val command = LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L)
		pipeline.ledger.register(command, parent)
		rows.reject(rows.hold(LowLevelBatch(1L, tick, tick, listOf(command)), "row").id)

		step()

		val outcome = published.single() as AppliedOutcome.OperatorRejected
		assertThat(CommandOutcomeText.lineOf(outcome)).isEqualTo("approve_train(T1): rejected by operator.")
		assertThat(rejections.map { it.call }).containsExactly("approve_train(T1)")
	}

	@Test
	fun `a V2 row past K reads as the STALE_SNAPSHOT outcome line of the call`() {
		holdCancel()

		repeat(4) { step() }

		val outcome = published.single() as AppliedOutcome.CommandOutcome
		assertThat(outcome.call).isEqualTo("cancel_route(R7)")
		assertThat(CommandOutcomeText.of(outcome)).startsWith("REFUSED (STALE_SNAPSHOT, REPLAN) — ")
	}

	@Test
	fun `an approved V2 cancel reads as released`() {
		rows.approve(holdCancel())

		step()

		assertThat(published)
			.single()
			.transform { CommandOutcomeText.of(it as AppliedOutcome.CommandOutcome) }
			.isEqualTo(CommandOutcomeText.RELEASED)
	}
}
