/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandEmission
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.cutReplyToolRefusal
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.stringParam
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * What the V2 tools read for their pre-check (Issue #1588; ADR part 2 §2.3, "a tool result is a pre-check against
 * the cycle's snapshot"): the route table built at wiring (`buildRouteTable`, Issue #1588 PR 1) and the latest
 * published planning snapshot. The wiring publishes one per LLM context before `run()`; the tools never build a
 * table and never read the live network.
 *
 * @property routeTable the arm's table, the one the routing thread translates with
 * @property snapshot the latest published planning snapshot (the routing thread's source as well)
 * @since Issue #1588
 */
class V2ToolInputs(
	val routeTable: RouteTable,
	val snapshot: () -> DispatchLoopSnapshot
)

/** The `route` parameter of `cancel_route` and `renew_route`: a route id `R<n>`. */
internal const val ROUTE_PARAM = "route"

/**
 * A V2 tool's pre-check and emission (Issue #1588): [command] is checked on the latest published snapshot with
 * [CommandTranslator.preCheck], the check the routing thread repeats at N. A refusal is one #1463 Q5 line with at
 * most three alternatives and only names of the surface; an accepted call goes to the hand-off through
 * [SinkHolder.tryEmitCommand], within the per-cycle action cap. Its outcome comes in the next cycle message.
 */
internal suspend fun preCheckAndEmit(
	command: HighLevelCommand,
	inputs: V2ToolInputs,
	sinkHolder: SinkHolder
): ToolResult {
	CommandTranslator.preCheck(inputs.snapshot(), inputs.routeTable, command)?.let { refusal ->
		return refused(refusal.denial)
	}
	cutReplyToolRefusal()?.let { return it }
	if (!sinkHolder.tryEmitCommand(command)) {
		notHandedOver(sinkHolder)?.let { return it }
		val denial =
			Denial.Plain(
				DenialCode.ACTION_LIMIT_EXCEEDED,
				"this tick's budget of ${sinkHolder.maxActionsPerTick} actions is spent; end your turn"
			)
		return refused(denial)
	}
	return ToolResult.Success(ACCEPTED)
}

/**
 * The result of a call [SinkHolder.tryEmitCommand] just refused because the hand-off's run has ended
 * ([SinkHolder.lastCommandEmission] is [CommandEmission.NOT_HANDED_OVER]), or `null` for a cap refusal. Not the
 * model's error, so no coded refusal: nothing more of the run is carried out.
 */
private fun notHandedOver(sinkHolder: SinkHolder): ToolResult.Error? =
	ToolResult.Error(NOT_HANDED_OVER).takeIf {
		sinkHolder.lastCommandEmission == CommandEmission.NOT_HANDED_OVER
	}

/**
 * The result of an accepted V2 call (ADR part 2 §2.3: at most about 25 tokens). The call is not echoed: the result
 * answers it; the outcome line of the next cycle message names the call with the model's own arguments.
 */
internal const val ACCEPTED: String = "accepted; its outcome comes in the next cycle message."

/** The result of a V2 call the hand-off refused because its run has ended (Issue #1588). */
internal const val NOT_HANDED_OVER: String = "not carried out: the run has ended; end your turn."

private fun refused(denial: Denial): ToolResult.Error =
	ToolResult.Error(
		CommandOutcomeText.refusal(denial),
		rejection = RejectionCode.of(denial.code),
		denial = denial
	)

/**
 * `set_route(train, target, via?)` (ADR part 2 §2.3, Issue #1588): set a train's next route to [target], a signal,
 * a station track or the train's exit. No `from`: the routing side works the origin out where the train is.
 * `via` names the route key of one candidate when several reach the target.
 */
class SetRouteTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "set_route"

	override val description: String =
		"Set a train's next route to a target: a signal, a station track or the train's exit. The route starts " +
			"where the train is. Give via only when a refusal lists route keys to choose from."

	override val parameters: List<DomainToolParameter> =
		listOf(
			DomainToolParameter("train", "The train, copied from the cycle message", DomainToolParameterType.String),
			DomainToolParameter(
				"target",
				"The target, copied from a NEXT SECTION line or the STATION TOPOLOGY section",
				DomainToolParameterType.String
			),
			DomainToolParameter(
				"via",
				"Optional: the route key a refusal listed",
				DomainToolParameterType.String,
				required = false
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val train = args.stringParam("train") ?: return blank("train")
		val target = args.stringParam("target") ?: return blank("target")
		return preCheckAndEmit(HighLevelCommand.SetRoute(train, target, args.stringParam("via")), inputs, sinkHolder)
	}
}

/**
 * `cancel_route(route)` (ADR part 2 §2.3, Issue #1588): cancel a route by its id. A route its train has entered is
 * released only by the train; with the train in approach the start signal goes to STOP at once and the release is
 * deferred. The `emergency` argument belongs to the leaf "the other V2 tools".
 */
class CancelRouteByIdTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "cancel_route"

	override val description: String =
		"Cancel a route by its id (like R17) when no train needs it. A route its train has entered cannot be " +
			"cancelled."

	override val parameters: List<DomainToolParameter> = listOf(routeParameter())

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val route = args.stringParam(ROUTE_PARAM) ?: return blank(ROUTE_PARAM)
		return preCheckAndEmit(HighLevelCommand.CancelRoute(route), inputs, sinkHolder)
	}
}

/**
 * `renew_route(route)` (ADR part 2 §2.3, Issue #1588; kernel renewal #1589): keep a route set against the
 * simulator's expiry. It counts against the per-tick action cap like every other action.
 */
class RenewRouteTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "renew_route"

	override val description: String =
		"Keep a route (like R17) set against the simulator's expiry while its train still needs it. Real routes " +
			"do not expire."

	override val parameters: List<DomainToolParameter> = listOf(routeParameter())

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val route = args.stringParam(ROUTE_PARAM) ?: return blank(ROUTE_PARAM)
		return preCheckAndEmit(HighLevelCommand.RenewRoute(route), inputs, sinkHolder)
	}
}

private fun routeParameter(): DomainToolParameter =
	DomainToolParameter(
		ROUTE_PARAM,
		"The route id, like R17, copied from the cycle message",
		DomainToolParameterType.String
	)

private fun blank(parameter: String): ToolResult.Error =
	ToolResult.Error("$parameter is required and must be a non-blank string", rejection = RejectionCode.BLANK_ARGUMENT)
