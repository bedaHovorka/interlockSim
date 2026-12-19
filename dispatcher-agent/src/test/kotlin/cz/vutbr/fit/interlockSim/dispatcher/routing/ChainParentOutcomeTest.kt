/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1639): one outcome for a multi-route set_route on the routed drain.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * A multi-route `set_route` on the routed drain (Issue #1639; traffic-simulation-expert ruling 2026-12-12): one
 * parent, several `SetRoute` children, one outcome. A refused middle child keeps the earlier route, the later child
 * is not carried out, and the one outcome line names the route refused, the signal where the train stands and what
 * the parent still changed (the earlier routes set, the routes a reroute released).
 */
class ChainParentOutcomeTest {
	private val fixture = RoutedDrainFixture()
	private val channel = AppliedOutcomeChannel()

	private fun child(
		from: String,
		to: String,
		after: String?
	) = LowLevelCommand.SetRoute(
		"T1",
		from,
		to,
		"$from-$to",
		null,
		author = ActionAuthor.LLM,
		parentSeq = 0L,
		afterSetRouteOf = after
	)

	@Test
	fun `a refused middle route gives one outcome naming it and where the train stands`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", "S1", "S2") } returns RouteRequestResult.Reserved("T1", 1)
				every { requestRoute("T1", "S2", "S5") } returns RouteRequestResult.Conflict("s5", "T2")
			}
		val applier = fixture.routedApplier(actuator, outcomeSink = channel)
		val parent =
			RoutedDecision(
				HighLevelCommand.SetRoute("T1", "B"),
				CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, "")
			)
		fixture.post(
			child("S1", "S2", null) to parent,
			child("S2", "S5", "S1-S2") to parent,
			child("S5", "B", "S2-S5") to parent
		)

		fixture.drain(applier)

		verify(exactly = 0) { actuator.requestRoute("T1", "S5", "B") }
		assertThat(fixture.results().last(), name = "the later route").isInstanceOf(CommitResult.NotCarried::class)
		val outcome = channel.drainSince(0L).filterIsInstance<AppliedOutcome.ParentOutcome>().single()
		assertThat(outcome.call).isEqualTo("set_route(T1, B)")
		assertThat(CommandOutcomeText.ofParent(outcome)).isEqualTo(
			"REFUSED (CONFLICT, ${outcome.denial!!.denialClass.name}) — to S5 not set, stops at S2; " +
				"still changed: route S1 -> S2 of train T1 set."
		)
	}

	/** Drains [children] of one parent standing for [command] and returns its one outcome line. */
	private fun outcomeLine(
		actuator: NetworkActuatorPort,
		command: HighLevelCommand,
		vararg children: LowLevelCommand
	): String {
		val applier = fixture.routedApplier(actuator, outcomeSink = channel)
		val parent =
			RoutedDecision(command, CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, ""))
		fixture.post(*children.map { it to parent }.toTypedArray())
		fixture.drain(applier)
		return CommandOutcomeText.ofParent(channel.drainSince(0L).filterIsInstance<AppliedOutcome.ParentOutcome>().single())
	}

	@Test
	fun `a granted chain of several routes is one compact line from its first signal to its target`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", any(), any()) } answers { RouteRequestResult.Reserved("T1", 1) }
			}

		val line =
			outcomeLine(
				actuator,
				HighLevelCommand.SetRoute("T1", "B"),
				child("S1", "S2", null),
				child("S2", "S5", "S1-S2"),
				child("S5", "B", "S2-S5")
			)

		assertThat(line).isEqualTo("applied — 3 routes set, S1 -> B.")
	}

	@Test
	fun `a refused first route names that route and its start signal as the stop`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { requestRoute("T1", "S1", "S2") } returns RouteRequestResult.Conflict("s2", "T2")
			}

		val line =
			outcomeLine(
				actuator,
				HighLevelCommand.SetRoute("T1", "B"),
				child("S1", "S2", null),
				child("S2", "B", "S1-S2")
			)

		assertThat(line).isEqualTo("REFUSED (CONFLICT, ${conflictClass()}) — to S2 not set, stops at S1.")
	}

	@Test
	fun `a reroute broken at its second route names the release and the route set as still changed`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns RouteRelease(anyReleased = true, deferredBlockIds = emptyList())
				every { requestRoute("T1", "A", "S2") } returns RouteRequestResult.Reserved("T1", 1)
				every { requestRoute("T1", "S2", "C") } returns RouteRequestResult.Conflict("c1", "T2")
			}

		val line =
			outcomeLine(
				actuator,
				HighLevelCommand.Reroute("T1", "C"),
				LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L),
				child("A", "S2", null).copy(afterReleaseOf = "R1"),
				child("S2", "C", "A-S2")
			)

		assertThat(line).isEqualTo(
			"REFUSED (CONFLICT, ${conflictClass()}) — to C not set, stops at S2; " +
				"still changed: route R1 released; route A -> S2 of train T1 set."
		)
	}

	private fun conflictClass(): String =
		RouteRequestResult
			.Conflict("x", "T2")
			.denial.denialClass.name
}
