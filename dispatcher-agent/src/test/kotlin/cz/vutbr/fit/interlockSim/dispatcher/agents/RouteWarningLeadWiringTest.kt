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
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.OrphanReservationSweeper
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.di.dispatcherAgentModule
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadShuntingLoopContext
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.commonCoreTestModule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * The warning lead time of the YOUR ROUTES block (Issue #1249) comes from the model profile (#1587), never a constant:
 * the Koin binding of [KoogAgentFactory] reads the declared profile's `warningLeadTimeSimSeconds` through
 * [YourRoutesSources], and the factory hands it to the agent it creates.
 */
class RouteWarningLeadWiringTest : DispatcherKoinTestBase() {
	private var profile: DispatcherModelProfile =
		checkNotNull(DispatcherModelProfiles.shipped.byId("thinkingcap-qwen-dispatcher"))
			.copy(warningLeadTimeSimSeconds = 33.0)

	override fun getTestModules(): List<Module> =
		listOf(
			dispatcherAgentModule,
			commonCoreTestModule,
			module { single<DispatcherModelProfile> { profile } }
		)

	@Test
	fun `the Koin factory binding's sources read the declared profile's lead time and the published sweeper's deadline`() {
		loadShuntingLoopContext().use { context ->
			assertThat(YourRoutesSources.warningLeadOf(context.scope.get<DispatcherModelProfile>())).isEqualTo(33.0)
			assertThat(YourRoutesSources.deadlineSourceOf(context.scope), name = "no sweeper published yet").isNull()

			val sweeper = mockk<OrphanReservationSweeper> { every { deadlineOf("Train #1") } returns 77.0 }
			context.scope.publish(sweeper)
			assertThat(YourRoutesSources.deadlineSourceOf(context.scope)?.invoke("Train #1")).isEqualTo(77.0)
		}
	}

	@Test
	fun `the factory hands its lead time and deadline source to the agent it creates`() {
		val agentService = KoogAgentFactoryTest.CapturingAgentService()
		loadNetworkContext(NetworkResources.VYHYBNA_XML).use { context ->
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
					routeWarningLeadSimSeconds = 33.0,
					routeDeadlineSourceProvider = { { owner -> if (owner == "Train #1") 77.0 else null } }
				)
			runBlocking { factory.createAgent(context) }
		}

		val yourRoutes = checkNotNull(agentService.capturedYourRoutes)
		assertThat(yourRoutes.warningLeadSimSeconds).isEqualTo(33.0)
		assertThat(yourRoutes.extraDeadline("Train #1")).isEqualTo(77.0)
	}
}
