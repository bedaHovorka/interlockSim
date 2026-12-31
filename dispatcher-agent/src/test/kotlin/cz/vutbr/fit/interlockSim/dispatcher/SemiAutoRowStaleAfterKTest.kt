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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * A SEMI_AUTO row is subject to K (requirement 7; ADR part 1 §4; Issue #1619): it is translated when it is held,
 * which stamps N, and an approval whose drain D has D − N > K is refused `STALE_SNAPSHOT` with author `OPERATOR`.
 * K counts control steps (drains), never wall time. Converted from the tests of the modal
 * `SemiAutoApprovalGateway` wiring (Issue #806), whose approver the non-modal row replaces.
 */
@DisplayName("A SEMI_AUTO row approved after K drains is refused STALE_SNAPSHOT with author OPERATOR (Issue #1619)")
@Timeout(10, unit = TimeUnit.SECONDS)
class SemiAutoRowStaleAfterKTest {
	/**
	 * An inline applier in SEMI_AUTO whose control step [step]s the snapshot tick. A [sink] takes the operator events in
	 * place of the fixture's own, which only fills [rejections].
	 */
	internal class Fixture(
		sink: OperatorRejectionSink? = null
	) {
		val networkActuator: NetworkActuatorPort =
			mockk(relaxed = true) {
				every { requestRoute(any(), any(), any()) } returns RouteRequestResult.Reserved("T1", 1)
			}
		val approvedTrains = mutableListOf<String>()
		val outcomes = mutableListOf<ActionOutcome>()
		val rejections = mutableListOf<OperatorRejection>()
		val rows = SemiAutoRowHolder()
		val queue = DirectDecisionHandOff()
		var tick = N
		private val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = networkActuator,
				onApproveTrain = admitting { approvedTrains += it },
				modeState = DispatcherModeState().apply { setOverride(DispatcherMode.SEMI_AUTO) },
				semiAutoRows = rows,
				operatorRejectionSink = sink ?: OperatorRejectionSink { rejections += it },
				correlationMap = CommandCorrelationMap(),
				actionOutcomeSink = { outcomes += it },
				routeTable = RouteTable.EMPTY,
				snapshotSource = { DispatchLoopSnapshot(emptyList(), emptyList(), emptyList(), tick = tick) }
			)

		/** Posts [decision] (author LLM) and runs the control step at N, which holds it as a row. */
		fun holdAtN(decision: HighLevelCommand): Long {
			queue.postAll(listOf(decision), ActionAuthor.LLM)
			applier.onControlStep()
			return rows.views().single().id
		}

		/** One control step at the next tick. */
		fun step() {
			tick++
			applier.onControlStep()
		}

		fun state(): SemiAutoRowState = rows.views().single().state
	}

	@Test
	fun `an approval at D = N + 3 is refused STALE_SNAPSHOT with author OPERATOR`() {
		val f = Fixture()
		val id = f.holdAtN(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		f.step()
		f.step()
		assertThat(f.rows.approve(id), name = "still waiting at D = N + 2").isTrue()
		// The operator approved after drain N + 2; the first drain after the approval is N + 3.

		f.step()

		verify(exactly = 0) { f.networkActuator.requestRoute(any(), any(), any()) }
		assertThat(f.state()).isEqualTo(SemiAutoRowState.STALE)
		val stale = f.outcomes.single()
		assertThat(stale.denial?.code).isEqualTo(DenialCode.STALE_SNAPSHOT)
		assertThat(stale.authored.author).isEqualTo(ActionAuthor.OPERATOR)
	}

	@Test
	fun `an approval before drain N + 2 commits with author OPERATOR`() {
		val f = Fixture()
		val id = f.holdAtN(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		f.step()
		f.rows.approve(id)

		f.step()

		verify(exactly = 1) { f.networkActuator.requestRoute("T1", "zA", "doA1") }
		assertThat(f.state()).isEqualTo(SemiAutoRowState.COMMITTED)
		val committed = f.outcomes.single()
		assertThat(committed.denial).isEqualTo(null)
		assertThat(committed.authored.author).isEqualTo(ActionAuthor.OPERATOR)
	}

	@Test
	fun `a row never approved is refused stale at D = N + 3 and never committed later`() {
		val f = Fixture()
		val id = f.holdAtN(HighLevelCommand.ApproveTrain("T1"))
		repeat(3) { f.step() }

		assertThat(f.state()).isEqualTo(SemiAutoRowState.STALE)
		assertThat(f.rows.approve(id), name = "a stale row cannot be approved").isEqualTo(false)
		repeat(3) { f.step() }

		assertThat(f.approvedTrains).isEmpty()
		assertThat(f.outcomes.map { it.denial?.code }).containsExactly(DenialCode.STALE_SNAPSHOT)
	}

	@Test
	fun `a rejected row is recorded once, is no refusal and is never committed`() {
		val f = Fixture()
		val id = f.holdAtN(HighLevelCommand.ApproveTrain("T1"))
		f.rows.reject(id)

		repeat(4) { f.step() }

		assertThat(f.approvedTrains).isEmpty()
		assertThat(f.outcomes, name = "no action outcome, no refusal").isEmpty()
		assertThat(f.rejections.map { it.trainId }).containsExactly("T1")
		assertThat(f.state()).isEqualTo(SemiAutoRowState.REJECTED)
	}

	private companion object {
		const val N = 10L
	}
}
