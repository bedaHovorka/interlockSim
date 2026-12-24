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

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCycle
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.dispatcher.EmergencyPoster
import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandEmission
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.NoOpTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.cutReplyToolRefusal
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.refused
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.resolveTrainId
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
 * @property emergencyPoster the arm's way onto the emergency channel, read when a tool posts (Issue #1639:
 *   `cancel_route` with `emergency` posts there as soon as the tool runs); `null` on an arm without the channel,
 *   where the argument is refused
 * @since Issue #1588
 */
class V2ToolInputs(
	val routeTable: RouteTable,
	val snapshot: () -> DispatchLoopSnapshot,
	val emergencyPoster: () -> EmergencyPoster? = { null }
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

/** What one train argument of a V2 tool came to: the canonical name of a known train, or the refusal. */
private class TrainArgument(
	val id: String,
	val refusal: ToolResult.Error?
)

/**
 * [raw] as the canonical name of a train of the cycle's snapshot, active trains first, then queued ones: the exact
 * name, or the number of exactly one known train, bare (Issue #1805) or as `#N` (Issue #1828; [resolveTrainId]). An
 * unknown or ambiguous name is refused `UNKNOWN_TRAIN` with up to three known names; [argument] leads the detail of
 * another argument than `train`.
 */
private fun V2ToolInputs.train(
	raw: String,
	argument: String = ""
): TrainArgument {
	val current = snapshot()
	val known =
		current.snapshot.trainPerceptions.map { it.trainId } + current.queuedTrains.map { it.trainId }
	resolveTrainId(raw, known.toSet())?.let { return TrainArgument(it, null) }
	val denial =
		Denial.Plain(
			DenialCode.UNKNOWN_TRAIN,
			"${argument}not a train name; copy the full name",
			alternatives = known.distinct().take(CommandOutcomeText.MAX_ALTERNATIVES)
		)
	return TrainArgument(raw, refused(denial))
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

/**
 * `set_route(train, target, via?)` (ADR part 2 §2.3, Issue #1588): set a train's next route to [target], a signal,
 * a station track or the train's exit. No `from`: the routing side works the origin out where the train is.
 * `via` names the key alias (`K<n>`, Issue #1639) of one candidate when several reach the target.
 */
class SetRouteTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "set_route"

	override val description: String =
		"Set a train's next route to a target: a signal, a station track or the train's exit. The route starts " +
			"where the train is. Give via only when a refusal lists key aliases to choose from."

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
				"Optional: the key alias (like K12) a refusal listed",
				DomainToolParameterType.String,
				required = false
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val name = args.stringParam("train") ?: return blank("train")
		val target = args.stringParam("target") ?: return blank("target")
		val train = inputs.train(name)
		train.refusal?.let { return it }
		return preCheckAndEmit(HighLevelCommand.SetRoute(train.id, target, args.stringParam("via")), inputs, sinkHolder)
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
			"cancelled. With emergency true its start signal goes to STOP at once, also on an entered route."

	override val parameters: List<DomainToolParameter> =
		listOf(
			routeParameter(),
			DomainToolParameter(
				EMERGENCY_PARAM,
				"Optional: true to put the start signal to STOP at once, for danger only",
				DomainToolParameterType.Boolean,
				required = false
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val route = args.stringParam(ROUTE_PARAM) ?: return blank(ROUTE_PARAM)
		if (args.isTrue(EMERGENCY_PARAM)) return postEmergency(route)
		return preCheckAndEmit(HighLevelCommand.CancelRoute(route), inputs, sinkHolder)
	}

	/**
	 * `cancel_route(route, emergency = true)` (ADR part 2 §2.6, Issue #1639): pre-checked like the plain cancel, then
	 * posted to the emergency channel at once, outside the cycle batch and the per-cycle cap (putting a signal to
	 * STOP is always allowed); a cycle that times out later does not withdraw it. The pre-check refuses only an
	 * unknown id; on a route its train has entered the STOP half is carried out and the release half is refused at
	 * D, which the result says.
	 */
	private suspend fun postEmergency(route: String): ToolResult {
		val snapshot = inputs.snapshot()
		CommandTranslator
			.preCheck(snapshot, inputs.routeTable, HighLevelCommand.CancelRoute(route, emergency = true))
			?.let { return refused(it.denial) }
		cutReplyToolRefusal()?.let { return it }
		// Issue #1639 review: as a routed post after the end of the run, an emergency post then is not carried out.
		if (sinkHolder.runEnded()) return ToolResult.Error(NOT_HANDED_OVER)
		val poster =
			inputs.emergencyPoster()
				?: return refused(Denial.Plain(DenialCode.DROPPED_INVALID, "no emergency channel on this arm"))
		// Issue #1639 review (traffic-simulation-expert ruling): the post carries its own cycle's id, with the cycle's
		// O as both O and N; only an arm with no hand-off cycle stamps the snapshot the tool read.
		val cycle =
			sinkHolder.emergencyCycleSource()
				?: EmergencyCycle(cycleId = snapshot.tick, observedTick = snapshot.tick, snapshotTick = snapshot.tick)
		if (!poster.post(LowLevelCommand.EmergencyCancel(route, ActionAuthor.LLM, 0L), cycle)) {
			return refused(Denial.Plain(DenialCode.DROPPED_INVALID, "dropped by the dispatcher mode"))
		}
		sinkHolder.recordEmergency(HighLevelCommand.CancelRoute(route, emergency = true))
		val entered = snapshot.snapshot.routes.any { it.routeId == route && it.entered }
		return ToolResult.Success(if (entered) EMERGENCY_ENTERED else EMERGENCY_POSTED)
	}
}

/** The `emergency` parameter of `cancel_route` (Issue #1639). */
internal const val EMERGENCY_PARAM = "emergency"

/** The result of an emergency cancel of a route its train has not entered (ADR part 2 §2.6). */
internal const val EMERGENCY_POSTED: String = "posted; the start signal goes to STOP at the next step."

/**
 * The result of an emergency cancel of a route its train has entered (ADR part 2 §2.6,
 * `EmergencyCancelEnteredRouteStopsTest`): putting a signal to STOP is always allowed, releasing an entered route is
 * not.
 */
internal const val EMERGENCY_ENTERED: String =
	"signal at STOP; route kept: train inside, release needs nouzové rušení závěru."

/** Whether the argument [name] is `true` (a JSON boolean, or the string `true` a model may send). */
private fun Map<String, Any?>.isTrue(name: String): Boolean =
	when (val value = this[name]) {
		is Boolean -> value
		is String -> value.equals("true", ignoreCase = true)
		else -> false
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

/**
 * `reroute(train, target, via?)` (ADR part 2 §2.3, Issue #1639): cancel the train's live route it has not entered
 * and set one to another [target] in the same drain. If the new route is refused at the drain, the old one stays
 * released (the signal shows STOP) and nothing is set again; the outcome line names what was released.
 */
class RerouteTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "reroute"

	override val description: String =
		"Replace a train's route it has not entered by one to another target: a signal, a station track or the " +
			"train's exit. Give via only when a refusal lists key aliases to choose from."

	override val parameters: List<DomainToolParameter> =
		listOf(
			trainParameter(),
			DomainToolParameter("target", "The new target, copied from the cycle message", DomainToolParameterType.String),
			DomainToolParameter(
				"via",
				"Optional: the key alias (like K12) a refusal listed",
				DomainToolParameterType.String,
				required = false
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val name = args.stringParam(TRAIN_PARAM) ?: return blank(TRAIN_PARAM)
		val target = args.stringParam("target") ?: return blank("target")
		val train = inputs.train(name)
		train.refusal?.let { return it }
		return preCheckAndEmit(HighLevelCommand.Reroute(train.id, target, args.stringParam("via")), inputs, sinkHolder)
	}
}

/**
 * `hold_train(train, for_train, clear_of)` (ADR part 2 §2.3, Issue #1639): keep [train] at STOP until `for_train`
 * has cleared the point `clear_of`; the hold then ends by itself (`HoldRelease.AfterTrainClears`).
 */
class HoldTrainTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "hold_train"

	override val description: String =
		"Hold a train at its signal so that another train goes first; the hold ends by itself once the other " +
			"train has passed clear_of."

	override val parameters: List<DomainToolParameter> =
		listOf(
			trainParameter(),
			DomainToolParameter("for_train", "The train that goes first", DomainToolParameterType.String),
			DomainToolParameter(
				"clear_of",
				"The signal, switch or exit the other train must pass before the hold ends",
				DomainToolParameterType.String
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val name = args.stringParam(TRAIN_PARAM) ?: return blank(TRAIN_PARAM)
		val forName = args.stringParam("for_train") ?: return blank("for_train")
		val clearOf = args.stringParam("clear_of") ?: return blank("clear_of")
		val train = inputs.train(name)
		train.refusal?.let { return it }
		val forTrain = inputs.train(forName, "for_train: ")
		forTrain.refusal?.let { return it }
		return preCheckAndEmit(HighLevelCommand.HoldTrain(train.id, forTrain.id, clearOf), inputs, sinkHolder)
	}
}

/**
 * `release_hold(train)` (ADR part 2 §2.3, Issue #1639): end the hold of [train] now. A train with no hold is refused
 * `NO_ROUTE_HELD` at the drain. An emergency hold ends only by this tool (ADR §2.5).
 */
class ReleaseHoldTool(
	private val sinkHolder: SinkHolder,
	private val inputs: V2ToolInputs
) : DomainTool {
	override val name: String = "release_hold"

	override val description: String = "End the hold of a train now, so that it may go on."

	override val parameters: List<DomainToolParameter> = listOf(trainParameter())

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val name = args.stringParam(TRAIN_PARAM) ?: return blank(TRAIN_PARAM)
		val train = inputs.train(name)
		train.refusal?.let { return it }
		return preCheckAndEmit(HighLevelCommand.ReleaseHold(train.id), inputs, sinkHolder)
	}
}

/** The `train` parameter of the train tools. */
internal const val TRAIN_PARAM = "train"

private fun trainParameter(): DomainToolParameter =
	DomainToolParameter(TRAIN_PARAM, "The train, copied from the cycle message", DomainToolParameterType.String)

private fun routeParameter(): DomainToolParameter =
	DomainToolParameter(
		ROUTE_PARAM,
		"The route id, like R17, copied from the cycle message",
		DomainToolParameterType.String
	)

private fun blank(parameter: String): ToolResult.Error =
	ToolResult.Error("$parameter is required and must be a non-blank string", rejection = RejectionCode.BLANK_ARGUMENT)

/** The most words a V2 `no_op` reason takes (ADR part 2 §2.3, Issue #1639). */
internal const val NO_OP_REASON_MAX_WORDS: Int = 8

/**
 * `no_op(reason?)` of surface V2 (ADR part 2 §2.3, Issue #1639): the V2 text of the V1 tool, which it carries out
 * unchanged ([NoOpTool]: a silent cycle, `TickOutcome.LLM_NO_OP`). `reason` is optional and at most
 * [NO_OP_REASON_MAX_WORDS] words; longer reasons are cut to that many, never refused. Its success text says that
 * the tick is finished ([TICK_FINISHED]), so the model does not call it again (Issue #1803). The V1 `no_op` keeps its
 * schema and its result byte for byte.
 */
class V2NoOpTool(
	sinkHolder: SinkHolder
) : DomainTool {
	private val noOp = NoOpTool(sinkHolder)

	override val name: String = noOp.name

	override val description: String = "End a tick in which no action is needed."

	override val parameters: List<DomainToolParameter> =
		listOf(
			DomainToolParameter(
				"reason",
				"Optional: why, in at most $NO_OP_REASON_MAX_WORDS words",
				DomainToolParameterType.String,
				required = false
			)
		)

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val reason =
			args["reason"]
				?.toString()
				?.split(Regex("\\s+"))
				?.filter { it.isNotEmpty() }
				?.take(NO_OP_REASON_MAX_WORDS)
				?.joinToString(" ")
		val result = noOp.execute(if (reason.isNullOrEmpty()) emptyMap() else mapOf("reason" to reason))
		return if (result is ToolResult.Success) ToolResult.Success(TICK_FINISHED) else result
	}
}

/** The result of an accepted V2 `no_op` (Issue #1803): the tick is over, so no further call is asked for. */
internal const val TICK_FINISHED: String = "tick finished. Reply with one short sentence; call no tool."
