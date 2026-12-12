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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetCandidate
import cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery
import cz.vutbr.fit.interlockSim.context.navigation.RoutingServices
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.di.dispatcherAgentModule
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.KoogAgentPlanAdapter
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadShuntingLoopContext
import cz.vutbr.fit.interlockSim.lang.vocab.SignalId
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.module.Module
import org.koin.dsl.module
import java.util.concurrent.atomic.AtomicInteger

/**
 * Issue #1301 review (traffic-simulation-expert MUST 1): the reservation target query the
 * structural journey is picked from mutates navigation state confined to the simulation thread,
 * while [KoogAgentFactory.createAgent] runs lazily on the dispatcher thread in the first `plan()`,
 * with the simulation already running. So BASELINE and REVISED make no query call at all, and
 * REVISED_STRUCTURAL computes its journey before the run ([PreparedEntryJourney], prepared by the
 * `KoogAgentFactory` binding the example setup resolves) and makes no query call in `plan()`.
 */
@DisplayName("Issue #1301 — the structural journey is computed before the run, never in plan()")
class StructuralJourneyThreadingTest : DispatcherKoinTestBase() {
	/** The declared model profile the Koin binding reads (Issue #1587); set before the factory is resolved. */
	private var profile = checkNotNull(DispatcherModelProfiles.shipped.byTag("qwen2.5:7b-instruct"))

	override fun getTestModules(): List<Module> =
		listOf(
			dispatcherAgentModule,
			commonCoreTestModule,
			module { single<DispatcherModelProfile> { profile } }
		)

	private val vyhybnaJourney = EntryJourney("A", SignalId("zA"), SignalId("doB1"), "B")

	/** Counts every candidate query made through it. */
	private class CountingQuery(
		private val real: ReservationTargetQuery
	) : ReservationTargetQuery {
		val calls = AtomicInteger()

		override fun findReservationTargetCandidates(
			start: OrientedPathSeparator,
			ownerTrainId: String?
		): List<ReservationTargetCandidate> {
			calls.incrementAndGet()
			return real.findReservationTargetCandidates(start, ownerTrainId)
		}
	}

	/** A spy of [context] whose reservation target query counts its calls. */
	private fun countingContext(context: DefaultSimulationContext): Pair<DefaultSimulationContext, CountingQuery> {
		val realRouting = context.getRoutingServices()
		val query = CountingQuery(realRouting.getReservationTargetQuery())
		val routing =
			object : RoutingServices by realRouting {
				override fun getReservationTargetQuery(): ReservationTargetQuery = query
			}
		val spy = spyk(context) { every { getRoutingServices() } returns routing }
		return spy to query
	}

	private fun factory(
		agentService: AgentService,
		variant: PromptVariant,
		sinkHolder: SinkHolder,
		prepared: PreparedEntryJourney? = null
	) = KoogAgentFactory(
		toolRegistry = ToolGroupRegistry(),
		ollamaConfig = OllamaExecutorConfig(ollamaEndpoint = "http://127.0.0.1:1"),
		agentService = agentService,
		perceptionPort = mockk<NetworkPerceptionPort> { every { snapshot() } returns SimulationSnapshot.EMPTY },
		commandQueue = ActuatorCommandQueue(),
		dispatchLoopSensorPort = mockk<DispatchLoopSensorPort> { every { getQueuedTrains() } returns emptyList() },
		sinkHolder = sinkHolder,
		promptVariant = variant,
		stationCapacityProvider = { StationCapacity(2) },
		preparedEntryJourney = prepared
	)

	private val emptyObservation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY,
			unapprovedTrains = emptyList(),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	@ParameterizedTest
	@EnumSource(value = PromptVariant::class, names = ["BASELINE", "REVISED"])
	@DisplayName("BASELINE and REVISED agent construction makes no reservation target query")
	fun alphabeticalVariantsMakeNoQuery(variant: PromptVariant) {
		loadNetworkContext(NetworkResources.VYHYBNA_XML).use { context ->
			val (spy, query) = countingContext(context)
			val agentService = KoogAgentFactoryTest.CapturingAgentService()

			runBlocking { factory(agentService, variant, SinkHolder()).createAgent(spy) }

			assertThat(query.calls.get(), "query calls in createAgent").isEqualTo(0)
		}
	}

	@Test
	@DisplayName("a prepared journey is rendered and plan() makes no reservation target query")
	fun planMakesNoQueryWithAPreparedJourney() {
		loadNetworkContext(NetworkResources.VYHYBNA_XML).use { context ->
			// Before the run, on this (the building) thread.
			val prepared = PreparedEntryJourney.of(context)
			assertThat(prepared.journey).isEqualTo(vyhybnaJourney)
			val (spy, query) = countingContext(context)
			val agentService = KoogAgentFactoryTest.CapturingAgentService()
			val sinkHolder = SinkHolder()
			val adapter =
				KoogAgentPlanAdapter(
					agentFactory = factory(agentService, PromptVariant.REVISED_STRUCTURAL, sinkHolder, prepared),
					context = spy,
					fallbackDispatcher = Dispatcher { emptyList() },
					commandQueue = ActuatorCommandQueue(),
					sinkHolder = sinkHolder
				)

			runBlocking { adapter.plan(emptyObservation) }

			assertThat(query.calls.get(), "query calls in plan()").isEqualTo(0)
			assertThat(agentService.capturedSystemPrompt)
				.isNotNull()
				.contains("fromEndpointName=\"zA\", toEndpointName=\"doB1\")")
		}
	}

	@Test
	@DisplayName("the Koin KoogAgentFactory binding prepares the journey when the run is REVISED_STRUCTURAL")
	fun koinBindingPreparesTheJourney() {
		profile = profile.copy(promptVariant = PromptVariant.REVISED_STRUCTURAL)
		loadShuntingLoopContext().use { context ->
			val factory = context.scope.get<KoogAgentFactory>()

			assertThat(factory.preparedEntryJourney).isNotNull().transform { it.journey }.isEqualTo(vyhybnaJourney)
		}
	}

	@Test
	@DisplayName("the Koin KoogAgentFactory binding prepares nothing (no query) for REVISED")
	fun koinBindingPreparesNothingForRevised() {
		profile = profile.copy(promptVariant = PromptVariant.REVISED)
		loadShuntingLoopContext().use { context ->
			assertThat(context.scope.get<KoogAgentFactory>().preparedEntryJourney).isNull()
		}
	}

	/**
	 * The production guardrail (Issue #1301 review, Minor 1): an unprepared [PromptVariant.REVISED_STRUCTURAL]
	 * factory must not degrade by computing the journey inside [KoogAgentFactory.createAgent] — the
	 * reservation target query mutates navigation state confined to the simulation thread, while
	 * createAgent runs on the dispatcher thread with the simulation already running. The mis-wiring
	 * logs at ERROR instead, and the serializer renders its fail-soft rule-only example.
	 */
	@Test
	@DisplayName("an unprepared REVISED_STRUCTURAL factory stays inert and renders the rule-only example")
	fun unpreparedFactoryRendersRuleOnlyWithoutTheQuery() {
		loadNetworkContext(NetworkResources.VYHYBNA_XML).use { context ->
			val (spy, query) = countingContext(context)
			val agentService = KoogAgentFactoryTest.CapturingAgentService()

			runBlocking { factory(agentService, PromptVariant.REVISED_STRUCTURAL, SinkHolder()).createAgent(spy) }

			assertThat(query.calls.get(), "query calls in createAgent").isEqualTo(0)
			// "RULE. " opens the serializer's rule-only block, rendered only for a null journey —
			// the generic rule sentence alone also appears inside the worked examples.
			assertThat(agentService.capturedSystemPrompt)
				.isNotNull()
				.contains("RULE. Never invent a train name")
			assertThat(agentService.capturedSystemPrompt, "no structural worked example rendered")
				.isNotNull()
				.doesNotContain("request_route(trainName=")
		}
	}
}
