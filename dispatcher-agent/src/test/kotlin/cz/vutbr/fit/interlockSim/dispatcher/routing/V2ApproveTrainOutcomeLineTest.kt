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
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.single
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.dispatcher.ApplyFailureCode
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.NoDecisionChannel
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * A routed V2 `approve_train` (Issue #1630 review): V2 reuses the V1 tool, so its parent carries the decision-family
 * [HighLevelCommand.ApproveTrain] and the V2 call ([RoutedDecision.v2Call]). What came of it reaches the next cycle
 * message as the one V2 outcome line headed by the call; the same command without a V2 call keeps its V1 outcome, so
 * the V1 text stays byte-equal. The parent reaches the
 * routed drain through an approved SEMI_AUTO row.
 */
@DisplayName("A routed V2 approve_train reads as its V2 outcome line, a V1 one as before (Issue #1630)")
@Timeout(20, unit = TimeUnit.SECONDS)
class V2ApproveTrainOutcomeLineTest {
	private var tick = 1L
	private var activeTrains = 0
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
	private var admission: AdmissionOutcome = AdmissionOutcome.Admitted
	private val applier =
		DispatchDecisionApplier(
			queue = NoDecisionChannel,
			networkActuator = mockk<NetworkActuatorPort>(relaxed = true),
			onApproveTrain = { admission },
			activeTrainCountProvider = { activeTrains },
			maxConcurrentTrains = CAPACITY,
			modeState = mode,
			semiAutoRows = rows,
			correlationMap = CommandCorrelationMap(),
			outcomeSink = { published += it },
			snapshotSource = { DispatchLoopSnapshot.EMPTY.copy(tick = tick) },
			routed = pipeline,
			routeTable = RouteTable.EMPTY
		)

	private fun holdRow(v2Call: String?): Long {
		val parent =
			RoutedDecision(
				HighLevelCommand.ApproveTrain("T1"),
				CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM),
				v2Call
			)
		val command = LowLevelCommand.AdmitTrain("T1", ActionAuthor.LLM, 0L)
		pipeline.ledger.register(command, parent)
		return rows.hold(LowLevelBatch(1L, tick, tick, listOf(command)), "row").id
	}

	private fun step() {
		tick++
		applier.onControlStep()
	}

	private fun approveRow(v2Call: String?) {
		rows.approve(holdRow(v2Call))
		step()
	}

	@Test
	fun `an admitted V2 approve_train reads as applied under its call`() {
		approveRow("approve_train(T1)")

		val outcome = published.single() as AppliedOutcome.CommandOutcome
		assertThat(outcome.call).isEqualTo("approve_train(T1)")
		assertThat(CommandOutcomeText.of(outcome)).isEqualTo("applied.")
	}

	@Test
	fun `a V2 approve_train refused at commit reads as its refusal under its call`() {
		activeTrains = CAPACITY

		approveRow("approve_train(T1)")

		val outcome = published.single() as AppliedOutcome.CommandOutcome
		assertThat(outcome.call).isEqualTo("approve_train(T1)")
		assertThat(CommandOutcomeText.of(outcome))
			.isEqualTo(
				"REFUSED (CAP_EXCEEDED_APPLY, WAIT) — Admission of train T1 refused at apply time: " +
					"the station already holds 2 concurrent trains"
			)
	}
	}

	@Test
	fun `an approved row whose train is admitted already reads as APPROVE_REJECTED`() {
		admission = AdmissionOutcome.Refused.ALREADY_ADMITTED

		approveRow("approve_train(T1)")
		approveRow(v2Call = null)

		assertThat(CommandOutcomeText.of(published[0] as AppliedOutcome.CommandOutcome))
			.isEqualTo("REFUSED (APPROVE_REJECTED, NEVER) — already admitted; approve only queued trains")
		assertThat((published[1] as AppliedOutcome.Approved).reason).isEqualTo(ApplyFailureCode.APPROVE_REJECTED)
	}

	@Test
	fun `a V2 approve_train row past K reads as the STALE_SNAPSHOT line under its call`() {
		holdRow("approve_train(T1)")

		repeat(4) { step() }

		val outcome = published.single() as AppliedOutcome.CommandOutcome
		assertThat(outcome.call).isEqualTo("approve_train(T1)")
		assertThat(CommandOutcomeText.of(outcome)).startsWith("REFUSED (STALE_SNAPSHOT, REPLAN)")
	}

	@Test
	fun `a V1 approve_train keeps its V1 outcome`() {
		approveRow(v2Call = null)

		assertThat(published).single().isInstanceOf<AppliedOutcome.Approved>()
	}

	private companion object {
		const val CAPACITY = 2
	}
}
