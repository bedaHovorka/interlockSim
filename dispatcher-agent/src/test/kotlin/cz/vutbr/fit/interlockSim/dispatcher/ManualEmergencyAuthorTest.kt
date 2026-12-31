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
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * `ManualEmergencyAuthorTest` (traffic-simulation-expert ruling M2 on #1484): the MANUAL author table is one table.
 * `OPERATOR` passes with every action; `EMERGENCY_SYSTEM` passes with a restricting command only and is never
 * mode-gated on the emergency channel; the LLM passes with `no_op` only, so an LLM emergency post under MANUAL is
 * dropped and logged, and never reaches the queue. Outside MANUAL nothing is dropped.
 */
class ManualEmergencyAuthorTest {
	@Test
	fun `the author table under MANUAL`() {
		val manual = DispatcherMode.MANUAL
		val rows =
			ActionAuthor.entries.associate { author ->
				author to (
					!ManualModeAuthority.drops(manual, author, restricting = true) to
						!ManualModeAuthority.drops(manual, author, restricting = false)
				)
			}

		assertThat(rows.filterValues { it.first }.keys.toList(), name = "passes with a restricting command")
			.containsExactly(ActionAuthor.OPERATOR, ActionAuthor.EMERGENCY_SYSTEM)
		assertThat(rows.filterValues { it.second }.keys.toList(), name = "passes with any other command")
			.containsExactly(ActionAuthor.OPERATOR)
		assertThat(ManualModeAuthority.drops(DispatcherMode.AUTO, ActionAuthor.LLM, false), name = "AUTO").isFalse()
	}

	@Test
	fun `on the emergency channel an LLM post is dropped under MANUAL and an EMERGENCY_SYSTEM post is not`() {
		val queue = EmergencyCommandQueue { 1L }
		val poster = EmergencyPoster(queue, DispatcherModeState(DispatcherMode.MANUAL))

		assertThat(poster.post(LowLevelCommand.EmergencyCancel("R1", ActionAuthor.LLM, 0L)), name = "LLM").isFalse()
		assertThat(poster.post(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L)), name = "system")
			.isTrue()
		assertThat(poster.post(LowLevelCommand.EmergencyCancel("R1", ActionAuthor.OPERATOR, 0L)), name = "operator")
			.isTrue()
		assertThat(queue.pendingPosts(), name = "posts the queue accepted").isEqualTo(2)
	}

	@Test
	fun `the applier drops an LLM emergency cancel under MANUAL and lets the one of EMERGENCY_SYSTEM through`() {
		val outcomes = mutableListOf<ActionOutcome>()
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = mockk(relaxed = true),
				onApproveTrain = admitting(),
				modeState = DispatcherModeState(DispatcherMode.MANUAL),
				actionOutcomeSink = { outcomes += it },
				routeTable = RouteTable.EMPTY
			)
		val cancel = listOf(HighLevelCommand.CancelRoute("R1", emergency = true))

		applier.applyCommands(cancel, ActionAuthor.LLM, "", 1L)
		assertThat(outcomes, name = "the LLM's cancel is dropped unrecorded").isEqualTo(emptyList())

		applier.applyCommands(cancel, ActionAuthor.EMERGENCY_SYSTEM, "", 2L)
		assertThat(outcomes.map { it.authored.author }, name = "the system's cancel passes the gate")
			.containsExactly(ActionAuthor.EMERGENCY_SYSTEM)
	}
}
