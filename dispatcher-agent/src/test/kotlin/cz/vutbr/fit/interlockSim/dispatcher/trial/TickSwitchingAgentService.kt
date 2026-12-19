/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import cz.vutbr.fit.interlockSim.dispatcher.AppliedOutcomeFeed
import cz.vutbr.fit.interlockSim.dispatcher.agents.AgentService
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleMessageParts
import cz.vutbr.fit.interlockSim.dispatcher.agents.DispatchDecision
import cz.vutbr.fit.interlockSim.dispatcher.agents.DispatchObservation
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgent

/**
 * The agent service of a `JSON_PLAN` trial (Issue #1631): the cycles before [fromTick] are answered by the agent of
 * [before] (the inlined tool-calling agent, so a script rebuilds the corpus state exactly as in the tool-calling mode),
 * the cycles from [fromTick] on by the agent of [from] (the JSON-plan agent). Both agents get the same tools, prompt,
 * history and outcome feed. Test-only: production picks one service per run (`agentServiceFor`).
 */
class TickSwitchingAgentService(
	private val before: AgentService,
	private val from: AgentService,
	private val fromTick: Long,
	private val tick: () -> Long
) : AgentService {
	override suspend fun createDispatchAgent(
		modelName: String,
		tools: List<DomainTool>,
		systemPrompt: String?,
		cycleHistory: CycleHistory,
		outcomeFeed: AppliedOutcomeFeed?,
		stationCapacity: Int,
		messageParts: CycleMessageParts
	): KoogDispatchAgent {
		val early =
			before.createDispatchAgent(
				modelName,
				tools,
				systemPrompt,
				cycleHistory,
				outcomeFeed,
				stationCapacity,
				messageParts
			)
		val late =
			from.createDispatchAgent(
				modelName,
				tools,
				systemPrompt,
				cycleHistory,
				outcomeFeed,
				stationCapacity,
				messageParts
			)
		return object : KoogDispatchAgent {
			override suspend fun decideAsync(observation: DispatchObservation): List<DispatchDecision> =
				(if (tick() >= fromTick) late else early).decideAsync(observation)

			override suspend fun close() {
				early.close()
				late.close()
			}
		}
	}
}
