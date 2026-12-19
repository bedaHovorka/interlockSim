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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeChannel
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.TickOutcome
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test

/**
 * The peak of the prompt size is checked without a model (Issue #1637, SP11.6; ruling of the
 * traffic-simulation-expert, 2026-12-08, placed 2026-12-12): [PromptPeakCheck] over hand-built worst-case cycle
 * messages, on both surfaces, each with the shipped profile of its surface — V1 with `qwen25-7b-instruct`, V2 with
 * `thinkingcap-qwen-dispatcher`.
 *
 * The worst case: [PEAK_TRAINS] trains present at once, all active, each standing at a signal with an exit and a
 * NEXT SECTION clause on the station's longest names; [WORST_OUTCOME_LINES] refused outcome lines; and the
 * skipped-trains note naming every train; on V2 the YOUR ROUTES block with one route per train (Issue #1249). For
 * Praha it is an upper bound on the #1489 peak (all 24 trains at once);
 * the count is a test constant because the timetable data of #1590 is in chain Y. vyhybna and Červený Újezd get the
 * same upper bound. The history block is off (`historyN = 0` ships): every worst-case message must then render whole
 * (no part cut) and the largest call must fit. With a history on (the sweep's [SWEEP_HISTORY_N], and
 * [LARGE_HISTORY_N] that its budget must cut) each history entry carries the action cap of route requests on the
 * longest names; the largest call must still fit, the history cut from its oldest end when it is over its budget.
 */
class PromptPeakCheckTest : DispatcherKoinTestBase() {
	private companion object {
		/** The #1489 Praha peak: 24 trains (#1590); an upper bound for every station here. */
		const val PEAK_TRAINS = 24

		/** Refused outcome lines of the last cycle: above the action cap of 3, with chain children. */
		const val WORST_OUTCOME_LINES = 8

		/** The `historyN` of the shipped sweep grid example (`SweepGrid`). */
		const val SWEEP_HISTORY_N = 3

		/** A `historyN` whose worst-case block is far over the history budget on both surfaces. */
		const val LARGE_HISTORY_N = 50

		/** The action cap per cycle of both shipped profiles: the route requests of one history entry. */
		const val ACTIONS_PER_ENTRY = 3
	}

	private val stations =
		listOf(
			"vyhybna" to NetworkResources.VYHYBNA_XML,
			"Červený Újezd" to NetworkResources.CERVENY_UJEZD_XML,
			"Praha hlavní nádraží" to NetworkResources.PRAHA_HLAVNI_NADRAZI_XML
		)

	private class Wired(
		val systemPrompt: String,
		val toolSchemaText: String,
		val topology: StationTopology
	)

	private fun wire(
		profile: DispatcherModelProfile,
		xml: String
	): Wired =
		loadNetworkContext(xml).use { context ->
			Station.from(context).applyBlockNames()
			val agentService = KoogAgentFactoryTest.CapturingAgentService()
			val factory =
				KoogAgentFactory(
					toolRegistry = ToolGroupRegistry(),
					ollamaConfig = OllamaExecutorConfig(ollamaEndpoint = "http://127.0.0.1:1"),
					agentService = agentService,
					perceptionPort = mockk<NetworkPerceptionPort> { every { snapshot() } returns SimulationSnapshot.EMPTY },
					commandQueue = ActuatorCommandQueue(),
					dispatchLoopSensorPort =
						mockk<DispatchLoopSensorPort> { every { getQueuedTrains() } returns emptyList() },
					sinkHolder = SinkHolder(maxActionsPerTick = profile.maxActionsPerTick),
					emissionPoster = RoutingHandOff(),
					promptVariant = profile.promptVariant,
					v2InputsProvider = { V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }) },
					promptTokenFactor = profile.promptTokenFactor
				)
			runBlocking { factory.createAgent(context) }
			Wired(
				checkNotNull(agentService.capturedSystemPrompt),
				ToolSchemaText.of(checkNotNull(agentService.capturedTools)),
				StationTopologySerializer.describe(context)
			)
		}

	private fun longestFirst(names: List<String>): List<String> = names.sortedByDescending { PromptTokenEstimate.of(it) }

	/**
	 * The worst-case observation; with [orphanRoutes] every route belongs to a train that is neither active nor
	 * queued (an equally long name), so every YOUR ROUTES line also carries ORPHAN.
	 */
	private fun worstObservation(
		topology: StationTopology,
		orphanRoutes: Boolean
	): DispatchObservation {
		val signals = longestFirst(topology.signals.map { it.name })
		val exit = longestFirst(topology.inOuts).first()
		val trains = (1..PEAK_TRAINS).map { "Train #${1000 + it}" }
		return DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					simTime = 86_399.5,
					trainPositions = trains.map { TrainPositionReading(it, 0.0, 0.0, 0.0, null) },
					trainPerceptions =
						trains.mapIndexed { index, train ->
							TrainPerceptionReading(
								trainId = train,
								signalAheadName = signals[index % signals.size],
								signalAheadAspect = null,
								distanceToSignalAheadMetres = 0.0,
								currentSpeedLimitMps = 0.0,
								velocity = 0.0,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null,
								destinationInOutName = exit,
								scheduledArrivalTime = 0.0,
								isDwelling = true
							)
						},
					// Issue #1249: every train holds one route on the longest names, inside the warning lead time, with
					// three-digit ids and ages and two-digit renewals.
					routes =
						trains.mapIndexed { index, train ->
							RouteReading(
								routeId = "R${100 + index}",
								trainId = if (orphanRoutes) "Train #${2000 + index}" else train,
								fromName = signals[index % signals.size],
								toName = exit,
								sectionIds = listOf("s$index"),
								entered = false,
								setAtSimTime = 86_399.5 - 999,
								renewals = 99,
								expiresAtSimTime = 86_399.5 + 40
							)
						}
				),
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs =
				trains.mapIndexed { index, train ->
					BlockInputObservation(
						blockId = "k$index",
						towardSemaphoreName = signals[index % signals.size],
						candidateTargets = semaphoreCandidates(signals[(index + 1) % signals.size]),
						state = TrackFacility.State.OCCUPIED,
						ownerTrainId = train,
						isApproachingThisInput = true,
						pathSetUpTowardThisInput = false,
						pathAlreadyExtendedBeyond = false
					)
				}
		)
	}

	private fun worstOutcomes(
		surface: ToolSurface,
		topology: StationTopology
	): List<AppliedOutcome> {
		val signal = longestFirst(topology.signals.map { it.name }).first()
		return (1..WORST_OUTCOME_LINES).map { index ->
			when (surface) {
				ToolSurface.V1 ->
					AppliedOutcome.OriginNotContiguous(
						trainId = "Train #${1000 + index}",
						fromEndpointName = signal,
						toEndpointName = longestFirst(topology.inOuts).first(),
						reason =
							"Route origin '$signal' is not contiguous with train 'Train #${1000 + index}': the train holds " +
								"or occupies 2 block(s), none of which is bounded by '$signal'. Legal origins for this " +
								"train are: $signal.",
						id = CommandId(index.toLong()),
						tickIndex = 1L
					)
				ToolSurface.V2 ->
					AppliedOutcome.CommandOutcome(
						call =
							checkNotNull(
								CommandOutcomeText.callOf(HighLevelCommand.SetRoute("Train #${1000 + index}", signal, "K412"))
							),
						applied = false,
						denial =
							Denial.Plain(
								DenialCode.AMBIGUOUS_TARGET,
								"its exit is $signal",
								alternatives = listOf("K101", "K102", "K103")
							),
						id = CommandId(index.toLong()),
						tickIndex = 1L
					)
			}
		}
	}

	/** A history of [historyN] cycles, each with [ACTIONS_PER_ENTRY] route requests on the longest names. */
	private fun worstHistory(
		historyN: Int,
		topology: StationTopology
	): CycleHistory {
		val history = CycleHistory(capacity = historyN)
		val signal = longestFirst(topology.signals.map { it.name }).first()
		val exit = longestFirst(topology.inOuts).first()
		(1..historyN).forEach { cycle ->
			history.record(
				86_000.5 + cycle,
				TickOutcome.LLM_ACTIONS,
				(1..ACTIONS_PER_ENTRY).map { DispatchAction.RequestRoute("Train #${1000 + it}", signal, exit) }
			)
		}
		return history
	}

	/** Renders the worst-case cycle message of [surface] on [topology] with [budget]; returns it with its cuts. */
	private fun worstMessage(
		budget: PromptBudget,
		topology: StationTopology,
		leadSimSeconds: Double?,
		orphanRoutes: Boolean = false,
		historyN: Int = 0
	): Pair<String, CyclePromptCuts> {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val channel = AppliedOutcomeChannel()
		worstOutcomes(budget.surface, topology).forEach(channel::publish)
		val history = worstHistory(historyN, topology)
		val observation = worstObservation(topology, orphanRoutes)
		history.skippedTrainsNote.recordCycle(
			observation.snapshot.trainPositions
				.map { it.trainId }
				.toSet(),
			silent = true
		)
		val agent =
			KoogDispatchAgentImpl(
				aiAgent,
				history,
				channel,
				stationCapacity = PEAK_TRAINS,
				toolSurface = budget.surface,
				promptBudget = budget,
				yourRoutes = YourRoutesBlock(leadSimSeconds)
			)
		val cuts = CyclePromptCuts()
		runBlocking { withContext(cuts) { agent.decideAsync(observation) } }
		return prompts.single() to cuts
	}

	@Test
	fun `the hand-built worst case renders whole and its largest call fits num_ctx on both surfaces`() {
		val profiles = DispatcherModelProfiles.shipped
		listOf(profiles.byId("qwen25-7b-instruct")!!, profiles.byId("thinkingcap-qwen-dispatcher")!!).forEach { profile ->
			val budget = profile.promptBudget
			stations.forEach { (station, xml) ->
				val wired = wire(profile, xml)
				val (message, cuts) = worstMessage(budget, wired.topology, profile.warningLeadTimeSimSeconds)

				val result =
					PromptPeakCheck.check(
						budget,
						wired.systemPrompt,
						wired.toolSchemaText,
						listOf(message),
						profile.numCtx,
						profile.expectedNumPredict
					)

				val routesBlock = message.lines().filter { it.startsWith("YOUR ROUTES") || it.startsWith("- R1") }
				println(
					"PromptPeakCheckTest: ${budget.surface} ${profile.id} on $station: $result peak=${result.peakTokens} " +
						"yourRoutes=${budget.tokensOf(routesBlock.joinToString("\n"))}"
				)
				assertThat(cuts.cutParts, name = "${profile.id} on $station: cut parts").isEmpty()
				assertThat(
					message.lines().count {
						it.startsWith("- Train #") && "(active)" in it
					},
					name = "train lines"
				).isEqualTo(PEAK_TRAINS)
				val routeLines = message.lines().count { it.startsWith("- R1") }
				val expectedRouteLines = if (budget.surface == ToolSurface.V2) PEAK_TRAINS else 0
				assertThat(routeLines, name = "YOUR ROUTES lines").isEqualTo(expectedRouteLines)
				assertThat(result.fits, name = "${profile.id} on $station: ${result.peakTokens} < ${profile.numCtx}").isTrue()
			}
		}
	}

	@Test
	fun `with a history on, the largest call still fits num_ctx and an over-budget history is cut`() {
		val profiles = DispatcherModelProfiles.shipped
		listOf(profiles.byId("qwen25-7b-instruct")!!, profiles.byId("thinkingcap-qwen-dispatcher")!!).forEach { profile ->
			val budget = profile.promptBudget
			stations.forEach { (station, xml) ->
				val wired = wire(profile, xml)
				listOf(SWEEP_HISTORY_N, LARGE_HISTORY_N).forEach { historyN ->
					val (message, cuts) = worstMessage(budget, wired.topology, profile.warningLeadTimeSimSeconds, historyN = historyN)

					val result =
						PromptPeakCheck.check(
							budget,
							wired.systemPrompt,
							wired.toolSchemaText,
							listOf(message),
							profile.numCtx,
							profile.expectedNumPredict
						)

					val label = "${profile.id} on $station, historyN=$historyN"
					println("PromptPeakCheckTest: $label: $result peak=${result.peakTokens} cuts=${cuts.cutParts}")
					// The sweep's history renders whole; the large one is cut, never overflows.
					val expectedCuts = if (historyN == LARGE_HISTORY_N) setOf(PromptPart.CYCLE_HISTORY) else emptySet()
					assertThat(cuts.cutParts, name = "$label: cut parts").isEqualTo(expectedCuts)
					assertThat(result.fits, name = "$label: ${result.peakTokens} < ${profile.numCtx}").isTrue()
				}
			}
		}
	}

	@Test
	fun `the V2 worst case with ORPHAN on every route line still renders whole`() {
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byId("thinkingcap-qwen-dispatcher"))
		stations.forEach { (station, xml) ->
			val wired = wire(profile, xml)
			val (message, cuts) =
				worstMessage(profile.promptBudget, wired.topology, profile.warningLeadTimeSimSeconds, orphanRoutes = true)

			val routeLines = message.lines().filter { it.startsWith("- R1") }
			println(
				"PromptPeakCheckTest: ORPHAN variant on $station: yourRoutes=" +
					profile.promptBudget.tokensOf(
						message.lines().filter { it.startsWith("YOUR ROUTES") || it.startsWith("- R1") }.joinToString("\n")
					)
			)
			assertThat(cuts.cutParts, name = "$station: cut parts").isEmpty()
			assertThat(routeLines.size, name = "$station: route lines").isEqualTo(PEAK_TRAINS)
			assertThat(routeLines.all { it.endsWith(", ORPHAN") }, name = "$station: every line ORPHAN").isTrue()
		}
	}

	@Test
	fun `the check takes the largest message and fails when the peak reaches num_ctx`() {
		val budget = PromptBudget(ToolSurface.V2)
		val messages = listOf("one two", "one two three four five", "one")

		val result = PromptPeakCheck.check(budget, "system prompt", "tool", messages, numCtx = 100L, numPredict = 50)

		assertThat(result.largestMessageIndex).isEqualTo(1)
		assertThat(result.largestMessageTokens).isEqualTo(5)
		assertThat(result.peakTokens).isEqualTo(2L + 1 + 5 + 50)
		assertThat(result.fits).isTrue()
		assertThat(PromptPeakCheck.check(budget, "system prompt", "tool", messages, 58L, 50).fits).isFalse()
	}
}
