/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools

import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.CancelRouteByIdTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.HoldTrainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.ReleaseHoldTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.RenewRouteTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.RerouteTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.SetRouteTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2NoOpTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Registry of the actuator tools available to Koog agents.
 *
 * [assembleAllTools] produces the **four-tool actuator surface** only
 * (`approve_train`, `request_route`, `cancel_route`, `no_op`) using a [SinkHolder]. Perception
 * tools (`signal_aspect`, `block_occupancy`, `train_position`, …) and dispatch-loop sensor tools
 * (`queued_trains`, `block_inputs`) are not part of the LLM tool surface — perception flows
 * through the single sim-thread-captured
 * [cz.vutbr.fit.interlockSim.dispatcher.observation.DispatcherObservationProjector] value instead
 * of LLM-queried tools. The perception/sensor port interfaces themselves still exist (used by the
 * projector and by [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory] for static
 * topology reads).
 */
class ToolGroupRegistry {
	companion object {
		private val logger = KotlinLogging.logger {}
	}

	/**
	 * Assemble the four-tool actuator surface for a Koog agent.
	 *
	 * Returns exactly four actuator tools:
	 * - `approve_train` — admit a queued train
	 * - `request_route` — reserve an end-to-end route
	 * - `cancel_route` — cancel a reserved route
	 * - `no_op` — explicitly signal no action this tick
	 *
	 * @param validEndpointNames Exact InOut/Signal names `request_route` validates against.
	 * @param sinkHolder Shared sink holder for this agent instance; all four tools emit to it.
	 * @param perceptionPort Optional off-thread-safe perception port supplying the **active**
	 *   trains for in-turn `trainId`/`trainName` validation in [CancelRouteTool] and
	 *   [RequestRouteTool]; `null` (the default) preserves the prior no-pre-check behavior.
	 * @param blockIds Static Block IDs, letting [RequestRouteTool] classify a rejected endpoint as
	 *   `ENDPOINT_IS_BLOCK_ID` rather than `UNKNOWN_ENDPOINT` — distinguishing the `kA` vs `A`
	 *   confusion the anti-hallucination checks target from a genuinely unknown name.
	 * @param sensorPort Optional dispatch-loop sensor port supplying the **queued** trains, for
	 *   the same validation in [ApproveTrainTool] and [RequestRouteTool]; `null` (the default)
	 *   preserves the prior no-pre-check behavior.
	 * @param inOutNames Static InOut names, letting [RequestRouteTool] reject an end-to-end route
	 *   aimed at the wrong end of the station while still allowing Signal-to-Signal section hops.
	 *   Empty (the default) disables that check.
	 * @return Four actuator tools. Neither port is an LLM-facing tool — the four-tool actuator
	 *   surface is unchanged, as [cz.vutbr.fit.interlockSim.dispatcher.agents.ActuatorToolSurface]
	 *   asserts at agent construction.
	 */
	fun assembleAllTools(
		validEndpointNames: Set<String>,
		sinkHolder: SinkHolder = SinkHolder(),
		perceptionPort: NetworkPerceptionPort? = null,
		sensorPort: DispatchLoopSensorPort? = null,
		blockIds: Set<String> = emptySet(),
		inOutNames: Set<String> = emptySet()
	): List<DomainTool> {
		logger.debug { "ToolGroupRegistry.assembleAllTools: assembling 4-tool actuator surface (SP2c.6)" }
		return listOf(
			ApproveTrainTool(sinkHolder, sensorPort, perceptionPort),
			RequestRouteTool(sinkHolder, validEndpointNames, perceptionPort, sensorPort, blockIds, inOutNames),
			CancelRouteTool(sinkHolder, perceptionPort),
			NoOpTool(sinkHolder)
		)
	}

	/**
	 * The eight tools of [cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface.V2] (Issues #1588, #1639):
	 * `approve_train` (the V1 tool with the typed refusal of Issue #1723), `set_route`, `reroute`, `cancel_route` by route id, `renew_route`,
	 * `hold_train`, `release_hold` and `no_op` with its V2 text ([V2NoOpTool], `reason?` of at most eight words).
	 */
	fun assembleV2Tools(
		inputs: V2ToolInputs,
		sinkHolder: SinkHolder,
		perceptionPort: NetworkPerceptionPort? = null,
		sensorPort: DispatchLoopSensorPort? = null
	): List<DomainTool> =
		listOf(
			ApproveTrainTool(sinkHolder, sensorPort, perceptionPort, typedRefusals = true),
			SetRouteTool(sinkHolder, inputs),
			RerouteTool(sinkHolder, inputs),
			CancelRouteByIdTool(sinkHolder, inputs),
			RenewRouteTool(sinkHolder, inputs),
			HoldTrainTool(sinkHolder, inputs),
			ReleaseHoldTool(sinkHolder, inputs),
			V2NoOpTool(sinkHolder)
		)
}
