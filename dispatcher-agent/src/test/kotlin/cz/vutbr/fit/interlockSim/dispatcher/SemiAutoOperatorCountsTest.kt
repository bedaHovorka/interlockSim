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
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The SEMI_AUTO rows the operator approved, and those taken past K without an approval, reach the run recorder as
 * separate events, each with its stale refusals (Issue #1729, F6): author `OPERATOR` alone cannot tell them apart,
 * so one end-of-run JSON could not judge a single step of the QA script.
 */
@DisplayName("SEMI_AUTO row approvals and expiries are reported apart (Issue #1729 F6)")
@Timeout(10, unit = TimeUnit.SECONDS)
class SemiAutoOperatorCountsTest {
	private class Events : OperatorRejectionSink {
		val taken = mutableListOf<Boolean>()
		val stale = mutableListOf<Boolean>()

		override fun onOperatorRejected(rejection: OperatorRejection) = Unit

		override fun onOperatorRowTaken(approved: Boolean) {
			taken += approved
		}

		override fun onOperatorRowStale(approved: Boolean) {
			stale += approved
		}
	}

	private val events = Events()
	private val rows = SemiAutoRowHolder()
	private val queue = DirectDecisionHandOff()
	private var tick = 10L
	private val networkActuator: NetworkActuatorPort =
		mockk(relaxed = true) {
			every { requestRoute(any(), any(), any()) } returns RouteRequestResult.Reserved("T1", 1)
		}
	private val applier =
		DispatchDecisionApplier(
			queue = queue,
			networkActuator = networkActuator,
			onApproveTrain = {},
			modeState = DispatcherModeState().apply { setOverride(DispatcherMode.SEMI_AUTO) },
			semiAutoRows = rows,
			operatorRejectionSink = events,
			correlationMap = CommandCorrelationMap(),
			routeTable = RouteTable.EMPTY,
			snapshotSource = { DispatchLoopSnapshot(emptyList(), emptyList(), emptyList(), tick = tick) }
		)

	private fun hold(decision: HighLevelCommand): Long {
		queue.postAll(listOf(decision), ActionAuthor.LLM)
		applier.onControlStep()
		return rows.views().maxOf { it.id }
	}

	private fun step() {
		tick++
		applier.onControlStep()
	}

	@Test
	fun `an approved row committed in time is one approval and no stale`() {
		val id = hold(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		rows.approve(id)

		step()

		assertThat(events.taken).containsExactly(true)
		assertThat(events.stale).isEmpty()
	}

	@Test
	fun `an approved row refused stale is an approved stale`() {
		val id = hold(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		step()
		step()
		rows.approve(id)

		step()

		assertThat(events.taken).containsExactly(true)
		assertThat(events.stale).containsExactly(true)
	}

	@Test
	fun `a row never approved is an expiry and its stale refusal is an expired stale`() {
		hold(HighLevelCommand.ApproveTrain("T1"))

		repeat(3) { step() }

		assertThat(events.taken).containsExactly(false)
		assertThat(events.stale).containsExactly(false)
		assertThat(events.taken.size).isEqualTo(1)
	}
}
