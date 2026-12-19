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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNull
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The static prompt parts of every shipped profile fit their budgets on every station, and with `num_predict` they
 * fit `num_ctx` (Issue #1637, SP11.6); a static part over its budget fails at wiring.
 */
class PromptStaticPartsBudgetTest : DispatcherKoinTestBase() {
	private val stations =
		listOf(
			"vyhybna" to NetworkResources.VYHYBNA_XML,
			"Červený Újezd" to NetworkResources.CERVENY_UJEZD_XML,
			"Praha hlavní nádraží" to NetworkResources.PRAHA_HLAVNI_NADRAZI_XML
		)

	private fun factory(
		profile: DispatcherModelProfile,
		agentService: KoogAgentFactoryTest.CapturingAgentService,
		promptTokenFactor: Double
	): KoogAgentFactory =
		KoogAgentFactory(
			toolRegistry = ToolGroupRegistry(),
			ollamaConfig = OllamaExecutorConfig(ollamaEndpoint = "http://127.0.0.1:1"),
			agentService = agentService,
			perceptionPort = mockk<NetworkPerceptionPort> { every { snapshot() } returns SimulationSnapshot.EMPTY },
			dispatchLoopSensorPort = mockk<DispatchLoopSensorPort> { every { getQueuedTrains() } returns emptyList() },
			sinkHolder = SinkHolder(maxActionsPerTick = profile.maxActionsPerTick),
			emissionPoster = RoutingHandOff(),
			promptVariant = profile.promptVariant,
			v2InputsProvider = { V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }) },
			promptTokenFactor = promptTokenFactor
		)

	/**
	 * The static parts the factory of [profile] wires on [xml] ([KoogAgentFactory.staticPartsOf]), checked against
	 * its real system prompt.
	 */
	private fun staticParts(
		profile: DispatcherModelProfile,
		xml: String,
		promptTokenFactor: Double = profile.promptTokenFactor
	): Map<PromptPart, String> =
		loadNetworkContext(xml).use { context ->
			Station.from(context).applyBlockNames()
			val agentService = KoogAgentFactoryTest.CapturingAgentService()
			val factory = factory(profile, agentService, promptTokenFactor)
			val parts = factory.staticPartsOf(context)
			runBlocking { factory.createAgent(context) }
			// Issue #1633: the route lines (ROUTES) sit inside the STATION TOPOLOGY, before the closing line of a cut
			// route block, which counts under STATION_TOPOLOGY.
			val topology = parts.getValue(PromptPart.STATION_TOPOLOGY)
			val cut = if (topology.endsWith(ROUTES_CLOSING_END)) topology.lastIndexOf("\n  (") else topology.length
			assertThat(
				parts.getValue(PromptPart.PROCEDURE) + "\n\n" + topology.substring(0, cut) +
					parts.getValue(PromptPart.ROUTES) + topology.substring(cut) + parts.getValue(PromptPart.WORKED_EXAMPLES),
				name = "the parts make up the system prompt"
			).isEqualTo(agentService.capturedSystemPrompt)
			parts
		}

	@Test
	fun `every static part of every shipped profile fits its budget on every station, and with num_predict num_ctx`() {
		DispatcherModelProfiles.shipped.profiles.values.forEach { profile ->
			val budget = profile.promptBudget
			stations.forEach { (station, xml) ->
				val tokens = staticParts(profile, xml).mapValues { (_, text) -> budget.tokensOf(text) }
				println("PromptStaticPartsBudgetTest: ${profile.id} on $station: $tokens")
				tokens.forEach { (part, count) ->
					assertThat(count, name = "${profile.id} on $station: $part").isLessThanOrEqualTo(budget.budgetOf(part))
				}
				assertThat(
					tokens.values.sum().toLong() + (profile.expectedNumPredict ?: 0),
					name = "${profile.id} on $station: static parts + num_predict"
				).isLessThan(profile.numCtx)
			}
		}
	}

	@Test
	fun `a static part over its budget fails the wiring check before any agent is built`() {
		val profile = DispatcherModelProfiles.shipped.byId("qwen25-7b-instruct")!!
		loadNetworkContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML).use { context ->
			Station.from(context).applyBlockNames()
			val agentService = KoogAgentFactoryTest.CapturingAgentService()

			assertFailure { factory(profile, agentService, promptTokenFactor = 4.0).checkWiring(context) }
				.isInstanceOf(IllegalStateException::class)
				.messageContains("STATION_TOPOLOGY")
			assertThat(agentService.capturedSystemPrompt, name = "no agent built").isNull()
		}
	}

	@Test
	fun `every shipped profile passes the wiring check on every station`() {
		DispatcherModelProfiles.shipped.profiles.values.forEach { profile ->
			stations.forEach { (_, xml) ->
				loadNetworkContext(xml).use { context ->
					Station.from(context).applyBlockNames()
					factory(profile, KoogAgentFactoryTest.CapturingAgentService(), profile.promptTokenFactor)
						.checkWiring(context)
				}
			}
		}
	}

	private companion object {
		/** The end of the closing line of a cut V1 route block (`StationTopologySerializer.routeSection`). */
		const val ROUTES_CLOSING_END = "NEXT SECTION line in the cycle message.)"
	}
}
