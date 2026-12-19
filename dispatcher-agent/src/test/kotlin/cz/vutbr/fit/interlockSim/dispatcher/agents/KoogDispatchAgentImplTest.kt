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
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Unit tests for [KoogDispatchAgentImpl] (SP2b.9, Issue #566).
 *
 * Covers the real Koog wiring: [KoogDispatchAgentImpl.decideAsync] must call the wrapped
 * `AIAgent.run(...)` exactly once per cycle and always return an empty decision list on success
 * (actuation already happens as actuator-tool side effects during the run), while letting any
 * thrown exception propagate — [cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter]
 * relies on that propagation to trigger its rule-based fallback.
 *
 * @since Issue #566 (SP2b.9 — Goal 10)
 */
class KoogDispatchAgentImplTest {
	private fun observation(
		vararg queuedTrainIds: String,
		approvedTrainCount: Int = 0
	) = DispatchObservation(
		snapshot =
			SimulationSnapshot.EMPTY.copy(
				trainPositions =
					List(approvedTrainCount) { index ->
						TrainPositionReading(
							trainId = "active-$index",
							velocity = 0.0,
							acceleration = 0.0,
							totalDistance = 0.0,
							frontSectionName = null
						)
					}
			),
		unapprovedTrains =
			queuedTrainIds.map {
				QueuedTrainObservation(trainId = it, destinationInOutName = "exitA", entryInOutName = "entryA")
			},
		innerBlockInputs = emptyList(),
		outerBlockInputs = emptyList()
	)

	@Test
	fun `a prompt budget of another tool surface than the agent's is refused`() {
		assertFailure {
			KoogDispatchAgentImpl(
				mockk<AIAgent<String, String>>(),
				toolSurface = ToolSurface.V1,
				promptBudget = PromptBudget(ToolSurface.V2)
			)
		}.isInstanceOf(IllegalArgumentException::class)
			.messageContains("promptBudget.surface V2 must equal toolSurface V1")
	}

	// ── Issue #893 (phase beta, task B1): NEXT SECTION facts on active-train lines ────────────

	/**
	 * Builds an observation with a single active train, optionally carrying a matching
	 * [TrainPerceptionReading] (destination + standing-at-signal facts) and block-input lists
	 * ([NextHopResolver] reads those to compute the NEXT SECTION clause).
	 */
	private fun singleActiveTrainObservation(
		trainId: String = "Train #1",
		destination: String? = "A",
		velocity: Double = 5.0,
		signalAheadName: String? = null,
		innerBlockInputs: List<BlockInputObservation> = emptyList(),
		outerBlockInputs: List<BlockInputObservation> = emptyList()
	): DispatchObservation {
		val perceptions =
			if (destination != null) {
				listOf(
					TrainPerceptionReading(
						trainId = trainId,
						signalAheadName = signalAheadName,
						signalAheadAspect = null,
						distanceToSignalAheadMetres = 0.0,
						currentSpeedLimitMps = 0.0,
						velocity = velocity,
						acceleration = 0.0,
						totalDistance = 0.0,
						frontSectionName = null,
						destinationInOutName = destination,
						scheduledArrivalTime = 0.0,
						isDwelling = velocity == 0.0
					)
				)
			} else {
				emptyList()
			}
		return DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					trainPositions =
						listOf(
							TrainPositionReading(
								trainId = trainId,
								velocity = velocity,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null
							)
						),
					trainPerceptions = perceptions
				),
			unapprovedTrains = emptyList(),
			innerBlockInputs = innerBlockInputs,
			outerBlockInputs = outerBlockInputs
		)
	}

	private fun blockInput(
		towardSemaphoreName: String,
		targetName: String?,
		ownerTrainId: String?,
		isApproachingThisInput: Boolean = false,
		pathSetUpTowardThisInput: Boolean = false,
		pathAlreadyExtendedBeyond: Boolean = false,
		blockId: String = "blk"
	): BlockInputObservation =
		BlockInputObservation(
			blockId = blockId,
			towardSemaphoreName = towardSemaphoreName,
			candidateTargets = semaphoreCandidates(targetName),
			state = TrackFacility.State.OCCUPIED,
			ownerTrainId = ownerTrainId,
			isApproachingThisInput = isApproachingThisInput,
			pathSetUpTowardThisInput = pathSetUpTowardThisInput,
			pathAlreadyExtendedBeyond = pathAlreadyExtendedBeyond
		)

	@Test
	@DisplayName("a qualifying input renders NEXT SECTION with quoted, field-style endpoint names")
	fun decideAsyncRendersNextSectionWithQuotedFieldStyleEndpoints() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs =
			singleActiveTrainObservation(
				trainId = "Train #1",
				innerBlockInputs =
					listOf(
						blockInput(
							towardSemaphoreName = "doB1",
							targetName = "doB2",
							ownerTrainId = "Train #1",
							isApproachingThisInput = true
						)
					)
			)

		runBlocking { agent.decideAsync(obs) }

		coVerify {
			aiAgent.run(match { prompt -> prompt.contains("from \"doB1\" to \"doB2\"") }, null)
		}
	}

	@Test
	@DisplayName("no owned input has a FREE next separator: wait wording, never \"blocked\" or \"occupied\"")
	fun decideAsyncRendersWaitWordingWithoutBlockedOrOccupied() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs =
			singleActiveTrainObservation(
				trainId = "Train #1",
				innerBlockInputs =
					listOf(
						blockInput(
							towardSemaphoreName = "doB1",
							targetName = null,
							ownerTrainId = "Train #1",
							isApproachingThisInput = true
						)
					)
			)

		runBlocking { agent.decideAsync(obs) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					prompt.contains("no section ahead is reservable this cycle") &&
						!prompt.contains("blocked", ignoreCase = true) &&
						!prompt.contains("occupied", ignoreCase = true)
				},
				null
			)
		}
	}

	@Test
	@DisplayName("path already extended beyond every owned input: needs-nothing wording with no route-request endpoints")
	fun decideAsyncRendersNeedsNothingWithNoEndpointsWhenAlreadyExtended() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs =
			singleActiveTrainObservation(
				trainId = "Train #1",
				innerBlockInputs =
					listOf(
						blockInput(
							towardSemaphoreName = "doB1",
							targetName = "doB2",
							ownerTrainId = "Train #1",
							isApproachingThisInput = true,
							pathAlreadyExtendedBeyond = true
						)
					)
			)

		runBlocking { agent.decideAsync(obs) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					prompt.contains("route already set — needs nothing this cycle.") &&
						!prompt.contains("NEXT SECTION") &&
						!prompt.contains("from \"doB1\" to \"doB2\"")
				},
				null
			)
		}
	}

	@Test
	@DisplayName("a queued train renders an approve-only line naming zero topology names")
	fun decideAsyncRendersQueuedTrainAsApproveOnlyWithZeroTopologyNames() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY,
				unapprovedTrains =
					listOf(QueuedTrainObservation(trainId = "T9", destinationInOutName = "zZZ_no_leak", entryInOutName = "zZZ_entry")),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)

		runBlocking { agent.decideAsync(obs) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					val queuedLine = prompt.lineSequence().first { it.contains("T9") }
					queuedLine.contains("needs approve_train only") && !queuedLine.contains("zZZ")
				},
				null
			)
		}
	}

	@Test
	@DisplayName("no block id from the observation appears anywhere in the rendered train-list segment")
	fun decideAsyncNeverRendersABlockIdInTheTrainListSegment() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs =
			singleActiveTrainObservation(
				trainId = "Train #1",
				innerBlockInputs =
					listOf(
						blockInput(
							towardSemaphoreName = "doB1",
							targetName = "doB2",
							ownerTrainId = "Train #1",
							isApproachingThisInput = true,
							blockId = "SECRET_BLOCK_ID"
						)
					)
			)

		runBlocking { agent.decideAsync(obs) }

		coVerify {
			aiAgent.run(match { prompt -> !prompt.contains("SECRET_BLOCK_ID") }, null)
		}
	}

	@Test
	@DisplayName("standing at a signal (velocity 0, signal ahead named) appends its clause before NEXT SECTION")
	fun decideAsyncAppendsStandingAtSignalClauseBeforeNextSection() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs =
			singleActiveTrainObservation(
				trainId = "Train #1",
				velocity = 0.0,
				signalAheadName = "doB1",
				innerBlockInputs =
					listOf(
						blockInput(
							towardSemaphoreName = "doB1",
							targetName = "doB2",
							ownerTrainId = "Train #1",
							isApproachingThisInput = true
						)
					)
			)

		runBlocking { agent.decideAsync(obs) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					prompt.contains(
						"standing at signal \"doB1\" (STOP); NEXT SECTION to reserve: from \"doB1\" to \"doB2\""
					)
				},
				null
			)
		}
	}

	// ── Issue #834 (SP2c.11, task 8): same-tick same-target dedup across active trains ────────

	/**
	 * Builds an observation with two active trains, both owning an
	 * [BlockInputObservation.isApproachingThisInput] input targeting the same
	 * [candidateTargets][BlockInputObservation.candidateTargets] target -- the scenario
	 * [NextHopResolver.resolveAll] must dedup so the two arms cannot disagree about who gets
	 * the section (mirrors [RuleBasedDispatcher.checkAllInputs]'s `claimedSeparators`).
	 */
	private fun twoActiveTrainsTargetingTheSameSeparatorObservation(): DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					trainPositions =
						listOf(
							TrainPositionReading(
								trainId = "Train #1",
								velocity = 5.0,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null
							),
							TrainPositionReading(
								trainId = "Train #2",
								velocity = 5.0,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null
							)
						)
				),
			unapprovedTrains = emptyList(),
			innerBlockInputs =
				listOf(
					blockInput(
						towardSemaphoreName = "doB1",
						targetName = "sharedSep",
						ownerTrainId = "Train #1",
						isApproachingThisInput = true
					),
					blockInput(
						towardSemaphoreName = "doC1",
						targetName = "sharedSep",
						ownerTrainId = "Train #2",
						isApproachingThisInput = true
					)
				),
			outerBlockInputs = emptyList()
		)

	@Test
	@DisplayName("two active trains targeting the same separator: exactly one NEXT SECTION Hop to it is rendered")
	fun decideAsyncDedupesNextSectionAcrossTwoTrainsTargetingTheSameSeparator() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(twoActiveTrainsTargetingTheSameSeparatorObservation()) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					val hopOccurrences =
						Regex("""NEXT SECTION to reserve: from ".*?" to "sharedSep"""")
							.findAll(prompt)
							.count()
					hopOccurrences == 1
				},
				null
			)
		}
	}

	@Test
	@DisplayName("the losing train's line does not claim the track ahead is occupied or blocked")
	fun decideAsyncLoserLineNeverImpliesTrackIsBlockedOrOccupied() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(twoActiveTrainsTargetingTheSameSeparatorObservation()) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					val loserLine = prompt.lineSequence().first { it.contains("Train #2") }
					!loserLine.contains("blocked", ignoreCase = true) &&
						!loserLine.contains("occupied", ignoreCase = true) &&
						!loserLine.contains("no section ahead is reservable")
				},
				null
			)
		}
	}

	@Test
	@DisplayName("the same observation rendered twice produces a byte-identical prompt (determinism)")
	fun decideAsyncRendersByteIdenticalPromptsForTheSameObservation() {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val agent = KoogDispatchAgentImpl(aiAgent)
		val obs = twoActiveTrainsTargetingTheSameSeparatorObservation()

		runBlocking {
			agent.decideAsync(obs)
			agent.decideAsync(obs)
		}

		assertThat(prompts).hasSize(2)
		assertThat(prompts[0]).isEqualTo(prompts[1])
	}

	@Test
	fun `decideAsync returns empty list and calls agent run once on success`() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		val decisions = runBlocking { agent.decideAsync(observation("T1")) }

		assertThat(decisions).isEmpty()
		coVerify(exactly = 1) { aiAgent.run(any(), null) }
	}

	@Test
	fun `decideAsync passes a prompt mentioning queued train ids to agent run`() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(observation("T1", "T2")) }

		coVerify {
			aiAgent.run(
				match { prompt -> prompt.contains("T1") && prompt.contains("T2") },
				null
			)
		}
	}

	@Test
	fun `decideAsync passes a prompt reminding to approve_train when trains are queued`() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(observation("T1")) }

		coVerify {
			aiAgent.run(
				match { prompt -> prompt.contains("approve_train") },
				null
			)
		}
	}

	@Test
	fun `decideAsync omits the approve_train reminder when no trains are queued`() {
		// Locks the `observation.unapprovedTrains.isNotEmpty()` false branch of buildUserPrompt:
		// with an empty queue, the per-cycle reminder must not appear (the LLM has nobody to
		// approve, and a stray reminder was observed to prompt it to hallucinate approve_train
		// calls for nonexistent train ids).
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val emptyObservation =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY,
				unapprovedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)

		runBlocking { agent.decideAsync(emptyObservation) }

		coVerify {
			aiAgent.run(
				match { prompt -> !prompt.contains("approve_train") && !prompt.contains("Reminder") },
				null
			)
		}
	}

	@Test
	fun `decideAsync renders the skipped-trains note before the current state, also with the history disabled`() {
		// Issue #1413: the next cycle message names the trains with no accepted route request in the previous cycle.
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val history = CycleHistory(capacity = 0)
		history.skippedTrainsNote.recordCycle(skippedTrainIds = setOf("T7"), silent = true)
		val agent = KoogDispatchAgentImpl(aiAgent, cycleHistory = history)
		val observationAtT =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY.copy(simTime = 42.5),
				unapprovedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)

		runBlocking { agent.decideAsync(observationAtT) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					prompt.contains("- T7\n") &&
						prompt.indexOf("TRAINS WITH NO ACCEPTED ROUTE REQUEST") in 0 until prompt.indexOf("Dispatch cycle at simTime")
				},
				null
			)
		}
	}

	@Test
	fun `decideAsync passes a prompt stating the simTime of the dispatch cycle`() {
		// Locks the simTime line of buildUserPrompt (the cycle's only dynamic timestamp).
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val observationAtT =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY.copy(simTime = 42.5),
				unapprovedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)

		runBlocking { agent.decideAsync(observationAtT) }

		coVerify {
			aiAgent.run(match { prompt -> prompt.contains("simTime=42.5") }, null)
		}
	}

	@Test
	fun `decideAsync passes a prompt that does not offer a direct set-switches-or-signals action`() {
		// SP2b.9 review follow-up (PR #811 Minor #1): the SetSignalAspect/SetSwitchPosition tools
		// were removed (the LLM may not mutate switches/signals outside the reservation flow), so
		// the per-cycle user prompt must not instruct the LLM to "set switches/signals" as a
		// direct actuator action — that would contradict the system prompt and invite the LLM to
		// hallucinate the removed tool's call shape. Switch and signal aspects change as a side
		// effect of requesting/canceling routes, which the prompt must say instead.
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(observation("T1")) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					!prompt.contains("set switches/signals") &&
						prompt.contains("side effect of requesting")
				},
				null
			)
		}
	}

	@Test
	fun `decideAsync passes a prompt stating the current active train count and cap without an extra tool call`() {
		// Goal 10 SP2b.9 follow-up: the LLM was observed to stop admitting queued trains for many
		// cycles despite free capacity, partly because learning the active count required an extra
		// perception-tool round-trip before it could even evaluate the admission precondition.
		// Stating it directly in the per-cycle prompt lets a one-shot decision happen immediately.
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val cap = RuleBasedDispatcher.DEFAULT_MAX_CONCURRENT_TRAINS

		runBlocking { agent.decideAsync(observation("T1", approvedTrainCount = 1)) }

		coVerify {
			aiAgent.run(
				match { prompt -> prompt.contains("Active (approved) trains right now: 1 / $cap") },
				null
			)
		}
	}

	@Test
	fun `decideAsync lists active train ids so the model never has to invent one`() {
		// Issue #847 round 2: with the perception tools gone, active trains were reported only as
		// a count, so the model had no id to use for a running train and invented one (a live run
		// produced trainId=4 and an approve_train for '1').
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(observation(approvedTrainCount = 2)) }

		coVerify {
			aiAgent.run(
				match { prompt -> prompt.contains("- active-0 (active)") && prompt.contains("- active-1 (active)") },
				null
			)
		}
	}

	@Test
	fun `decideAsync never renders a train's block position, which is not a valid route endpoint`() {
		// Issue #847 round 2 regression guard. The first cut of the active-train list rendered
		// `front at <frontSectionName>` — a *block* name — and the model promptly reused those
		// block names as request_route endpoints (48 rejected calls naming block "k1" in one run),
		// plus 18 more copying the literal "unknown section" null-fallback string. Never put a name
		// the actuator tools cannot accept into the live message.
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val withBlockPosition =
			observation(approvedTrainCount = 1).let { base ->
				base.copy(
					snapshot =
						base.snapshot.copy(
							trainPositions = base.snapshot.trainPositions.map { it.copy(frontSectionName = "k1") }
						)
				)
			}

		runBlocking { agent.decideAsync(withBlockPosition) }

		coVerify {
			aiAgent.run(
				match { prompt -> !prompt.contains("k1") && !prompt.contains("unknown section") },
				null
			)
		}
	}

	// ── Issue #893 iteration 3: turn-termination affordance ────────────────────────────────
	// Measured defect: the model never emits a final plain-text message, so cycles die of Koog
	// iteration exhaustion. The legacy trailing boilerplate never told the model a tick has a
	// hard end; it is replaced with a tail line that must be the LAST thing in the prompt.

	@Test
	fun `decideAsync passes a prompt with the turn-termination tail line as the very last line`() {
		// Reminder block present (queued train "T1") -- the tail line must still land after it.
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val tailLine =
			"When your actions for this tick are done, finish with one short plain-text sentence and " +
				"no further tool calls."

		runBlocking { agent.decideAsync(observation("T1")) }

		coVerify {
			aiAgent.run(
				match { prompt -> prompt.trimEnd().endsWith(tailLine) },
				null
			)
		}
	}

	@Test
	fun `decideAsync passes a prompt with the tail line last even when no trains are queued`() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)
		val tailLine =
			"When your actions for this tick are done, finish with one short plain-text sentence and " +
				"no further tool calls."
		val emptyObservation =
			DispatchObservation(
				snapshot = SimulationSnapshot.EMPTY,
				unapprovedTrains = emptyList(),
				innerBlockInputs = emptyList(),
				outerBlockInputs = emptyList()
			)

		runBlocking { agent.decideAsync(emptyObservation) }

		coVerify {
			aiAgent.run(
				match { prompt -> prompt.trimEnd().endsWith(tailLine) },
				null
			)
		}
	}

	@Test
	fun `decideAsync passes a prompt that drops the legacy tool-usage boilerplate`() {
		// "Then use the tools available to you ... Respond with plain text when finished." never
		// told the model a tick has a hard end -- superseded by the tail line above. The
		// switch/signal side-effect sentence between them is untouched, still locked by
		// `decideAsync passes a prompt that does not offer a direct set-switches-or-signals action`.
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } returns "done"
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.decideAsync(observation("T1")) }

		coVerify {
			aiAgent.run(
				match { prompt ->
					!prompt.contains("Then use the tools available to you") &&
						!prompt.contains("Respond with plain text when finished.")
				},
				null
			)
		}
	}

	@Test
	fun `decideAsync propagates exceptions from agent run instead of swallowing them`() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.run(any(), null) } throws RuntimeException("boom")
		val agent = KoogDispatchAgentImpl(aiAgent)

		assertFailure { runBlocking { agent.decideAsync(observation("T1")) } }
			.isInstanceOf<RuntimeException>()
			.messageContains("boom")
	}

	@Test
	@DisplayName(
		"KoogDispatchAgent stays a fun interface: SAM conversion compiles and default close is a no-op (#1072 review)"
	)
	fun samConversionCompilesAndDefaultCloseIsNoOp() {
		val agent: KoogDispatchAgent = KoogDispatchAgent { _ -> emptyList() }

		runBlocking { agent.close() }

		assertThat(agent).isInstanceOf<KoogDispatchAgent>()
	}

	@Test
	@DisplayName("close calls the Koog suspend close of the wrapped AIAgent exactly once (Issue #1072)")
	fun closeCallsKoogSuspendCloseExactlyOnce() {
		val aiAgent = mockk<AIAgent<String, String>>(relaxUnitFun = true)
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking { agent.close() }

		coVerify(exactly = 1) { aiAgent.close() }
	}

	@Test
	@DisplayName("close is idempotent: a second close does not call the Koog close again (Issue #1072)")
	fun closeIsIdempotentAcrossCalls() {
		val aiAgent = mockk<AIAgent<String, String>>(relaxUnitFun = true)
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking {
			agent.close()
			agent.close()
		}

		coVerify(exactly = 1) { aiAgent.close() }
	}

	@Test
	@DisplayName("close swallows an exception from the Koog close instead of propagating it (Issue #1072)")
	fun closeSwallowsExceptionsFromKoogClose() {
		val aiAgent = mockk<AIAgent<String, String>>()
		coEvery { aiAgent.close() } throws RuntimeException("close-boom")
		val agent = KoogDispatchAgentImpl(aiAgent)

		runBlocking {
			agent.close()
			agent.close() // idempotent under the guard: no second call and no second throw
		}

		coVerify(exactly = 1) { aiAgent.close() }
	}
}
