/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1639): reroute atomicity on the routed drain.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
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
import cz.vutbr.fit.interlockSim.dispatcher.changedBy
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

/**
 * `reroute` atomicity (Issue #1639; ADR part 2 §2.3, the reroute row): in one drain the old route is released, then
 * the new one is set. When the set half is refused at D, the released route stays released (the safe direction: the
 * signal shows STOP) and nothing is set again; the one outcome line of the call names the released route and the
 * refusal.
 */
class RerouteAtomicityTest {
	private val fixture = RoutedDrainFixture()
	private val channel = AppliedOutcomeChannel()
	private val reroute = HighLevelCommand.Reroute("T1", "C")

	private fun setHalf(): LowLevelCommand.SetRoute =
		LowLevelCommand.SetRoute(
			train = "T1",
			fromName = "A",
			toName = "C",
			routeKey = "A-C",
			precondition = RoutePrecondition(1L, "A-C", "A", listOf("c1"), emptyList()),
			afterReleaseOf = "R1",
			author = ActionAuthor.LLM,
			parentSeq = 0L
		)

	@Test
	fun `a set half refused at D leaves the old route released, sets nothing again and names both`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns RouteRelease(anyReleased = true, deferredBlockIds = emptyList())
				every { requestRoute("T1", "A", "C", any()) } returns
					RouteRequestResult.PreconditionChanged(
						"T1",
						"A",
						"C",
						1L,
						2L,
						Denial.PreconditionChanged(
							DenialCode.PRECONDITION_CHANGED,
							"section c1 is held by train 'T2'",
							conflictAt = ConflictElement(ConflictKind.SECTION, "c1", holder = "T2"),
							n = 1L,
							d = 2L
						)
					)
			}
		val applier = fixture.routedApplier(actuator, outcomeSink = channel)
		val parent =
			RoutedDecision(reroute, CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, ""))
		fixture.post(LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L) to parent, setHalf() to parent)

		fixture.drain(applier)

		verify(exactly = 1) { actuator.releaseRouteById("R1") }
		verify(exactly = 1) { actuator.requestRoute("T1", "A", "C", any()) }
		assertThat(fixture.results().first()).isInstanceOf(CommitResult.RouteReleased::class)
		val outcome = channel.drainSince(0L).filterIsInstance<AppliedOutcome.ParentOutcome>().single()
		assertThat(outcome.denial?.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(outcome.stillChanged).containsExactly("route R1 released")
		assertThat(outcome.call).isEqualTo("reroute(T1, C)")
		assertThat(CommandOutcomeText.ofParent(outcome)).isEqualTo(
			"REFUSED (PRECONDITION_CHANGED, REPLAN) — section c1 is held by train 'T2'; still changed: route R1 released."
		)
	}

	@Test
	fun `a granted reroute names the released route and the route it set`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns RouteRelease(anyReleased = true, deferredBlockIds = emptyList())
				every { requestRoute("T1", "A", "C", any()) } returns RouteRequestResult.Reserved("T1", 1)
			}
		val applier = fixture.routedApplier(actuator, outcomeSink = channel)
		val parent =
			RoutedDecision(reroute, CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, ""))
		fixture.post(LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L) to parent, setHalf() to parent)

		fixture.drain(applier)

		val outcome = channel.drainSince(0L).filterIsInstance<AppliedOutcome.ParentOutcome>().single()
		assertThat(outcome.denial).isEqualTo(null)
		assertThat(outcome.stillChanged).containsExactly("route R1 released", "route A -> C of train T1 set")
		assertThat(CommandOutcomeText.ofParent(outcome))
			.isEqualTo("applied — route R1 released; route A -> C of train T1 set.")
	}

	@Test
	fun `a reroute whose release took a chain names every released route`() {
		val actuator =
			mockk<NetworkActuatorPort>(relaxed = true) {
				every { releaseRouteById("R1") } returns
					RouteRelease(
						anyReleased = true,
						deferredBlockIds = emptyList(),
						chainRouteIds = listOf("R1", "R2", "R3")
					)
				every { requestRoute("T1", "A", "C", any()) } returns RouteRequestResult.Reserved("T1", 1)
			}
		val applier = fixture.routedApplier(actuator, outcomeSink = channel)
		val parent =
			RoutedDecision(reroute, CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, ""))
		fixture.post(LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L) to parent, setHalf() to parent)

		fixture.drain(applier)

		val outcome = channel.drainSince(0L).filterIsInstance<AppliedOutcome.ParentOutcome>().single()
		assertThat(outcome.stillChanged).containsExactly("routes R1, R2, R3 released", "route A -> C of train T1 set")
	}

	@Test
	fun `a release chain longer than three names its first and last route and the count`() {
		val release =
			RouteRelease(
				anyReleased = true,
				deferredBlockIds = emptyList(),
				chainRouteIds = listOf("R1", "R2", "R3", "R4", "R5")
			)

		assertThat(changedBy(LowLevelCommand.ReleaseRoute("R1", ActionAuthor.LLM, 0L), CommitResult.RouteReleased(release)))
			.isEqualTo("routes R1 to R5 (5) released")
	}
}
