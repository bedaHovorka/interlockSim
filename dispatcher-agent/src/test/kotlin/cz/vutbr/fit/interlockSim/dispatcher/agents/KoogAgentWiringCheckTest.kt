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
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.ActuatorCommandQueue
import cz.vutbr.fit.interlockSim.dispatcher.DecisionPoster
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The wiring check of an agent factory (Issue #1588, KTL review B3/B4 of #1674): a V2 tool surface without the
 * published [V2ToolInputs], or with an emission poster that is not a [RoutingHandOff] (which would drop every V2
 * command), fails at [KoogAgentFactory.checkWiring], before the run starts, not lazily on the first cycle.
 */
class KoogAgentWiringCheckTest {
	private val inputs = V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY })

	private fun factory(
		variant: PromptVariant,
		poster: DecisionPoster? = RoutingHandOff(),
		v2Inputs: V2ToolInputs? = inputs
	): KoogAgentFactory {
		val queue = ActuatorCommandQueue()
		return KoogAgentFactory(
			toolRegistry = ToolGroupRegistry(),
			ollamaConfig = OllamaExecutorConfig.forLocalTesting(),
			agentService = mockk(relaxed = true),
			perceptionPort = mockk(relaxed = true),
			commandQueue = queue,
			dispatchLoopSensorPort = mockk(relaxed = true),
			sinkHolder = SinkHolder(),
			emissionPoster = poster ?: queue,
			promptVariant = variant,
			v2InputsProvider = { v2Inputs }
		)
	}

	@Test
	fun `a V2 factory without the published V2 tool inputs fails the wiring check`() {
		assertFailure { factory(PromptVariant.V2, v2Inputs = null).checkWiring() }
			.isInstanceOf<IllegalStateException>()
			.messageContains("V2ToolInputs")
	}

	@Test
	fun `a V2 factory whose emission poster is not a routing hand-off fails the wiring check`() {
		assertFailure { factory(PromptVariant.V2, poster = null).checkWiring() }
			.isInstanceOf<IllegalStateException>()
			.messageContains("RoutingHandOff")
	}

	@Test
	fun `a correctly wired V2 factory passes the wiring check`() {
		factory(PromptVariant.V2).checkWiring()
	}

	@Test
	fun `every V1 factory passes the wiring check without V2 inputs or a routing hand-off`() {
		PromptVariant.entries
			.filter { it.toolSurface == ToolSurface.V1 }
			.forEach { factory(it, poster = null, v2Inputs = null).checkWiring() }
	}
}
