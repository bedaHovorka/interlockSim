/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import ai.koog.agents.core.agent.AIAgent
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEqualTo
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Tests for the "OUTCOMES OF YOUR PREVIOUS ACTIONS" block that [KoogDispatchAgentImpl.buildUserPrompt]
 * renders from a drained [AppliedOutcomeFeed] (Issue #893, phase beta, task B0).
 *
 * ## Why this closes a real gap
 *
 * Before task B0, [AppliedOutcomeChannel] (populated by
 * [cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier] on the kDisco simulation thread)
 * had exactly one drainer in the whole codebase:
 * [cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservationProjector.captureOnSimThread],
 * which production code never calls — only tests did, via the `DispatchTickLoop` path (removed by #1620). On the live
 * path ([cz.vutbr.fit.interlockSim.dispatcher.AgentLoopDriver] ->
 * [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter] -> [KoogDispatchAgentImpl]),
 * apply-time failures (e.g. `ALL_PATHS_BLOCKED`, 173 occurrences across the #847 baseline runs)
 * were therefore invisible to the model, which kept re-emitting the same refused command. These
 * tests drive [KoogDispatchAgentImpl] exactly as the live path does — through [decideAsync] with a
 * mocked `AIAgent`, capturing the rendered prompt — and assert the block's presence, content, and
 * drain-once lifecycle.
 *
 * @since Issue #893 (phase beta, task B0)
 */
@DisplayName("KoogDispatchAgentImpl renders OUTCOMES OF YOUR PREVIOUS ACTIONS (Issue #893 phase beta, task B0)")
class KoogDispatchAgentImplPromptTest {
	private fun emptyObservation(): DispatchObservation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY,
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	/**
	 * Builds a [KoogDispatchAgentImpl] wrapping a mocked `AIAgent` that records every prompt it is
	 * called with (in call order) instead of talking to a real LLM.
	 */
	private fun agentCapturingPrompts(outcomeFeed: AppliedOutcomeFeed?): Pair<KoogDispatchAgentImpl, MutableList<String>> {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		return KoogDispatchAgentImpl(aiAgent, outcomeFeed = outcomeFeed) to prompts
	}

	// ── AC1: drain-once ─────────────────────────────────────────────────────

	@Test
	@DisplayName("a Blocked outcome appears once with trainId/endpoints/reason, then is gone (drain-once)")
	fun blockedOutcomeAppearsOnceThenGone() {
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.Blocked(
				trainId = "T-block",
				fromEndpointName = "doA1",
				toEndpointName = "A",
				attemptedPaths = 2,
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }
		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(2)
		assertThat(prompts[0]).contains("OUTCOMES OF YOUR PREVIOUS ACTIONS")
		assertThat(prompts[0]).contains("T-block")
		assertThat(prompts[0]).contains("(doA1 -> A)")
		assertThat(prompts[0]).contains("REFUSED")
		// drain-once: nothing new was published, so the second cycle's prompt carries no block at all.
		assertThat(prompts[1]).doesNotContain("OUTCOMES OF YOUR PREVIOUS ACTIONS")
	}

	// ── AC2: OriginNotContiguous reason rendered verbatim ──────────────────────

	@Test
	@DisplayName("OriginNotContiguous outcome renders the kernel's reason verbatim")
	fun originNotContiguousReasonRenderedVerbatim() {
		val reason =
			"Route origin 'doA1' is not contiguous with train 'T-2': the train holds or occupies " +
				"1 block(s), none of which is bounded by 'doA1'. Legal origins for this train are: zB."
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.OriginNotContiguous(
				trainId = "T-2",
				fromEndpointName = "doA1",
				toEndpointName = "A",
				reason = reason,
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).contains(reason)
	}

	/** Publishes [outcome], runs one decision and returns the single prompt the agent built. */
	private fun promptFor(outcome: AppliedOutcome): String {
		val channel = AppliedOutcomeChannel()
		channel.publish(outcome)
		val (agent, prompts) = agentCapturingPrompts(channel)
		runBlocking { agent.decideAsync(emptyObservation()) }
		assertThat(prompts).hasSize(1)
		return prompts[0]
	}

	// ── #1007 (D9): GeometricallyImpossible is a permanent refusal, distinct from OriginNotContiguous ──

	@Test
	@DisplayName("GeometricallyImpossible renders as a permanent refusal, distinct from OriginNotContiguous")
	fun geometricallyImpossibleRenderedApartFromOriginNotContiguous() {
		val reason = "START signal zA faces away from InOut-B"

		val impossible =
			promptFor(AppliedOutcome.GeometricallyImpossible("T-1", "zA", "InOut-B", reason, CommandId(1L), 1L))
		val notContiguous =
			promptFor(AppliedOutcome.OriginNotContiguous("T-1", "zA", "InOut-B", reason, CommandId(1L), 1L))

		assertThat(impossible).contains(
			"- request_route for \"T-1\" (zA -> InOut-B): REFUSED — geometrically impossible, " +
				"this origin can never reach that target: $reason"
		)
		assertThat(notContiguous).contains("(zA -> InOut-B): REFUSED — $reason")
		assertThat(impossible).isNotEqualTo(notContiguous)
		// Only the outcome line is checked, so unrelated prompt text mentioning "retry" cannot break this.
		val impossibleLine = impossible.lines().single { it.contains("geometrically impossible") }
		assertThat(impossibleLine.lowercase()).doesNotContain("retry")
		assertThat(notContiguous.lowercase()).doesNotContain("retry")
	}

	// ── AC3: Conflicted omits the raw block id ─────────────────────────────────

	@Test
	@DisplayName("Conflicted outcome never names the raw block id, but does name the owning train")
	fun conflictedOutcomeOmitsBlockId() {
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.Conflicted(
				trainId = "T-3",
				fromEndpointName = "doB1",
				toEndpointName = "doB2",
				blockName = "W7",
				existingOwner = "T-9",
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).doesNotContain("W7")
		assertThat(prompts[0]).contains("T-9")
		assertThat(prompts[0]).contains("conflict")
	}

	// ── AC4: empty drain -> block absent entirely ──────────────────────────────

	@Test
	@DisplayName("an empty channel renders no OUTCOMES block at all (no bare header)")
	fun emptyChannelRendersNoBlock() {
		val channel = AppliedOutcomeChannel()
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).doesNotContain("OUTCOMES OF YOUR PREVIOUS ACTIONS")
	}

	@Test
	@DisplayName("no outcomeFeed wired at all renders no OUTCOMES block (pre-task-B0 callers unaffected)")
	fun noFeedWiredRendersNoBlock() {
		val (agent, prompts) = agentCapturingPrompts(null)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).doesNotContain("OUTCOMES OF YOUR PREVIOUS ACTIONS")
	}

	// ── AC5: determinism ────────────────────────────────────────────────────

	@Test
	@DisplayName("two identical published outcome sets render byte-identical OUTCOMES blocks with stable ordering")
	fun identicalPublishedSetsRenderByteIdenticalBlocks() {
		fun publishSameOutcomes(channel: AppliedOutcomeChannel) {
			channel.publish(
				AppliedOutcome.Blocked(
					trainId = "T-1",
					fromEndpointName = "doA1",
					toEndpointName = "A",
					attemptedPaths = 2,
					id = CommandId(1L),
					tickIndex = 1L
				)
			)
			channel.publish(
				AppliedOutcome.Conflicted(
					trainId = "T-2",
					fromEndpointName = "doB1",
					toEndpointName = "doB2",
					blockName = "W7",
					existingOwner = "T-9",
					id = CommandId(2L),
					tickIndex = 1L
				)
			)
		}

		fun outcomesBlockFor(channel: AppliedOutcomeChannel): String {
			val (agent, prompts) = agentCapturingPrompts(channel)
			runBlocking { agent.decideAsync(emptyObservation()) }
			return prompts[0]
				.substringAfter("OUTCOMES OF YOUR PREVIOUS ACTIONS")
				.substringBefore("Dispatch cycle")
		}

		val channelA = AppliedOutcomeChannel()
		publishSameOutcomes(channelA)
		val blockA = outcomesBlockFor(channelA)

		val channelB = AppliedOutcomeChannel()
		publishSameOutcomes(channelB)
		val blockB = outcomesBlockFor(channelB)

		assertThat(blockA).isEqualTo(blockB)
		// Sanity: the block is non-trivial (both outcomes rendered, in publish order).
		assertThat(blockA.indexOf("T-1") in 0 until blockA.indexOf("T-2")).isEqualTo(true)
	}

	// ── AC6: Released renders the current tool name, not the retired one (Issue #893
	// final-review wave, F1) ──────────────────────────────────────────────────

	/**
	 * `release_route` was retired in SP2c.6 (Issue #829); the four-tool actuator surface is
	 * `approve_train, request_route, cancel_route, no_op` (see `CancelRouteTool` KDoc). The
	 * [AppliedOutcome.Released] branch of [KoogDispatchAgentImpl]'s outcomes-block renderer
	 * still spelled out the retired name, so a model reading its own action history would see
	 * a tool name it can no longer call.
	 */
	@Test
	@DisplayName("a Released outcome (anyReleased=true) names the current tool cancel_route, not release_route")
	fun releasedOutcomeAnyReleasedTrueNamesCancelRoute() {
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.Released(
				trainId = "T-rel",
				anyReleased = true,
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).contains("cancel_route for \"T-rel\": applied.")
		assertThat(prompts[0]).doesNotContain("release_route")
	}

	@Test
	@DisplayName("a Released outcome (anyReleased=false) names the current tool cancel_route, not release_route")
	fun releasedOutcomeAnyReleasedFalseNamesCancelRoute() {
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.Released(
				trainId = "T-rel",
				anyReleased = false,
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).contains("cancel_route for \"T-rel\": applied — no reservation was held.")
		assertThat(prompts[0]).doesNotContain("release_route")
	}

	/**
	 * Issue #1050: a `cancel_route` that approach locking kept (or, per #1242, refused) must tell the model
	 * WHICH blocks stayed reserved and why, and that repeating the command only helps once the train has
	 * moved on (Issue #1244: otherwise the model repeats it while the train stands on the kept blocks).
	 */
	@Test
	@DisplayName("a Released outcome with deferred blocks reports a partial apply and explains the kept blocks (#1244)")
	fun releasedOutcomeWithDeferredBlocksReportsPartialApply() {
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.Released(
				trainId = "T-rel",
				anyReleased = true,
				deferredBlockIds = listOf("k1"),
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).contains("cancel_route for \"T-rel\": not fully applied")
		assertThat(prompts[0]).contains("(k1)")
		assertThat(prompts[0]).contains("every other block was freed")
		assertThat(prompts[0]).contains("stands on or may still enter some of them")
		assertThat(prompts[0]).contains("cannot yet cut the route past them")
		assertThat(prompts[0]).contains("booking windows (1 s) have closed")
		assertThat(prompts[0]).contains("extend its route instead")
	}

	// ── AC7: DivergesFromHeldRoute names the held target and the two ways out (Issue #1066,
	// review thread lABQi on PR #1082) ─────────────────────────────────────────

	/**
	 * The Issue #1066 refusal must tell the model the two things that CAN move the train forward:
	 * extend the route from the held target, or cancel the route first. A bare "REFUSED — reason"
	 * would leave the model retrying the identical request, which is exactly what the new outcome
	 * exists to stop. The reason text is asserted NOT to leak into this line: the guidance, not the
	 * kernel's diagnostic prose, is the part only this branch renders.
	 */
	@Test
	@DisplayName("DivergesFromHeldRoute names the held target, the extension and the cancel way out")
	fun divergesFromHeldRouteNamesExtendAndCancelGuidance() {
		val channel = AppliedOutcomeChannel()
		channel.publish(
			AppliedOutcome.DivergesFromHeldRoute(
				trainId = "T-1066",
				fromEndpointName = "zA",
				toEndpointName = "doB1",
				heldTarget = "doB2",
				reason = "non-contiguous merge for train T-1066",
				id = CommandId(1L),
				tickIndex = 1L
			)
		)
		val (agent, prompts) = agentCapturingPrompts(channel)

		runBlocking { agent.decideAsync(emptyObservation()) }

		assertThat(prompts).hasSize(1)
		assertThat(prompts[0]).contains("REFUSED — the train's route already continues toward doB2")
		assertThat(prompts[0]).contains("extend from doB2 or cancel the route first")
	}

	// ── Issue #973: UnresolvedEndpoint names the endpoint that does not exist ─────────────────

	/**
	 * A refusal that never reached pathfinding must name the endpoint the model has to correct,
	 * not claim "no route exists between these endpoints" (which now means only that the topology
	 * was searched and holds no path).
	 */
	@Test
	@DisplayName("UnresolvedEndpoint names the endpoint that does not exist on this network")
	fun unresolvedEndpointNamesTheMissingEndpoint() {
		val prompt =
			promptFor(
				AppliedOutcome.UnresolvedEndpoint(
					trainId = "T-1",
					fromEndpointName = "Nope",
					toEndpointName = "InOut-B",
					endpointName = "Nope",
					id = CommandId(1L),
					tickIndex = 1L
				)
			)

		assertThat(prompt).contains(
			"request_route for \"T-1\" (Nope -> InOut-B): REFUSED — endpoint 'Nope' does not exist on this network."
		)
	}

	// ── Issue #1465: a stale plan refused at the drain carries the kernel's reason verbatim ─────────

	@Test
	@DisplayName("PreconditionChanged carries the precondition reason verbatim")
	fun preconditionChangedCarriesTheReasonVerbatim() {
		val prompt =
			promptFor(
				AppliedOutcome.PreconditionChanged(
					trainId = "T-1",
					fromEndpointName = "zA",
					toEndpointName = "doB1",
					denial =
						Denial.PreconditionChanged(
							DenialCode.PRECONDITION_CHANGED,
							"Precondition changed between tick 7 and tick 9: section (1,1)-(2,1) is held by train 'T-2'",
							blockedBy = listOf("T-2"),
							conflictAt = ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)", "T-2"),
							n = 7L,
							d = 9L
						),
					id = CommandId(1L),
					tickIndex = 1L
				)
			)

		assertThat(prompt).contains(
			"request_route for \"T-1\" (zA -> doB1): REFUSED — the state changed since this route was planned: " +
				"Precondition changed between tick 7 and tick 9: section (1,1)-(2,1) is held by train 'T-2'"
		)
	}

	// ── #1572: one line per parent of several low-level commands ──

	@Test
	@DisplayName("A parent outcome names its first refusal and what its carried-out parts still changed")
	fun parentOutcomeNamesItsRefusalAndWhatStillChanged() {
		val refused =
			promptFor(
				AppliedOutcome.ParentOutcome(
					commandType = "reroute",
					trainId = "T-1",
					applied = false,
					denial = Denial.Plain(DenialCode.RELEASE_REFUSED, "Train T-2 stands on the route"),
					stillChanged = listOf("route R1 released"),
					id = CommandId(1L),
					tickIndex = 1L
				)
			)
		val applied =
			promptFor(
				AppliedOutcome.ParentOutcome("reroute", "T-1", true, null, listOf("route R1 released"), CommandId(2L), 1L)
			)

		assertThat(refused).contains(
			"- reroute for \"T-1\": REFUSED (RELEASE_REFUSED, WAIT) — Train T-2 stands on the route; " +
				"still changed: route R1 released."
		)
		assertThat(applied).contains("- reroute for \"T-1\": applied.")
	}

	@Test
	@DisplayName("A stale parent outcome shows its code and class, never N, D or K")
	fun staleParentOutcomeShowsNoTicks() {
		val prompt =
			promptFor(
				AppliedOutcome.ParentOutcome(
					commandType = "reroute",
					trainId = "T-1",
					applied = false,
					denial = Denial.Stale(DenialCode.STALE_SNAPSHOT, "Planned on the snapshot of tick 7", n = 7L, d = 10L, k = 2),
					stillChanged = emptyList(),
					id = CommandId(1L),
					tickIndex = 1L
				)
			)

		assertThat(prompt).contains(
			"- reroute for \"T-1\": REFUSED (STALE_SNAPSHOT, REPLAN) — planned on an older state of the station than " +
				"the one it reached; nothing changed."
		)
		assertThat(prompt).doesNotContain("tick 7")
	}
}
