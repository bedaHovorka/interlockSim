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

import cz.vutbr.fit.interlockSim.dispatcher.RejectionCode
import cz.vutbr.fit.interlockSim.dispatcher.bareDenial
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionSubject
import cz.vutbr.fit.interlockSim.ports.denial.Denial

/**
 * [DomainTool] decorator that reports every coded in-turn rejection to [onRejection].
 *
 * ## Why the tool boundary (Issue #847 round 4)
 *
 * It is the only place a live `shuntingLoopAI` run rejects anything. The LLM calls the four
 * actuator tools directly and their emissions reach the arm's hand-off through `SinkHolder`;
 * `ActionValidator`, the component that would otherwise produce [RejectionCode]s, has no live caller
 * (its only one, the never-constructed reference loop, was removed by Issue #1620). Consequently
 * `DispatcherRunSnapshot.rejectionsByCode` — the field #846's aggregator renders its "Failure
 * Modes" table from — was structurally always empty, and rounds 2 and 3 had to produce their
 * rejected-call figures by grepping the log.
 *
 * ## Invisible to the model
 *
 * The [ToolResult] is passed through **unchanged**. The error message is the channel that teaches
 * the model which argument to send next — round 3 established empirically, in
 * `KoogRealOllamaToolCallingTest`, that a token appearing only in a rejection's text does come back
 * in a later call — so rewriting or suppressing it here would undo the round-2 and round-3 work.
 *
 * ## Only coded errors count
 *
 * A [ToolResult.Error] with neither a `rejection` nor a `denial` is a port failure or an unavailable
 * sensor, not an argument the model got wrong. Counting it would inflate the very rate this exists to
 * measure. A coded error is recorded with its typed `denial` when it has one, which wins over the
 * legacy `rejection` (Issue #1461: `TARGET_NOT_TOWARD_OWN_EXIT` has no legacy code).
 *
 * @param delegate The real tool. Its [name], [description] and [parameters] are exposed unchanged,
 *   so the LLM-facing tool schema — and `ActuatorToolSurface.assertExactly`'s four-tool count — are
 *   unaffected.
 * @param onRejection Called with the [RecordedRejection] — the tool's name, the typed pre-check denial
 *   (Issue #1464) and the command's train and endpoints — on the agent driver thread, synchronously inside
 *   [execute]. Must be cheap: in production it is a counter increment on `DispatcherRunRecorder` and a
 *   snapshot read plus a map write on the last refusal board (`LastRefusalBoard`, Issue #1937).
 *
 * ## Why it lives in `agents` and not `agents.tools`
 *
 * `ActuatorToolSurfaceTest` scans the `agents.tools` package and asserts it contains **exactly**
 * the four actuator [DomainTool] classes — the literal SP2c.6 (#829) acceptance criterion. A
 * decorator is not an actuator tool, and placing it there would have quietly widened that surface
 * definition. The guard caught it; the class moved rather than the guard.
 *
 * @since Issue #847 round 4 (PR #891)
 */
class RejectionRecordingTool(
	private val delegate: DomainTool,
	private val onRejection: (RecordedRejection) -> Unit
) : DomainTool {
	override val name: String get() = delegate.name

	override val description: String get() = delegate.description

	override val parameters: List<DomainToolParameter> get() = delegate.parameters

	override suspend fun execute(args: Map<String, Any?>): ToolResult {
		val result = delegate.execute(args)
		val error = result as? ToolResult.Error
		val denial = error?.let { it.denial ?: it.rejection?.denialCode?.bareDenial(it.message) }
		if (denial != null) {
			val subject = subjectOf(delegate.name, args)
			onRejection(RecordedRejection(toolName = delegate.name, denial = denial, subject = subject))
		}
		return result
	}

	/**
	 * The subject of a call with [args]: the V1 argument names, or the V2 ones (Issue #1588) spelt as the drain
	 * records the same command (`recordedAs`): `train` as the train, `via` as `from`, `target` as `to`, and the
	 * `route` id of `cancel_route` and `renew_route` as `to`, so refusals of two routes or two trains never merge.
	 */
	private fun subjectOf(
		toolName: String,
		args: Map<String, Any?>
	): ActionSubject =
		ActionSubject(
			command = toolName,
			trainId = firstArg(args, TRAIN_ID_ARG, TRAIN_NAME_ARG, TRAIN_ARG),
			from = firstArg(args, FROM_ARG, VIA_ARG),
			to = firstArg(args, TO_ARG, TARGET_ARG, ROUTE_ARG)
		)

	private fun firstArg(
		args: Map<String, Any?>,
		vararg names: String
	): String = names.firstNotNullOfOrNull { args[it] }?.toString().orEmpty()

	private companion object {
		const val TRAIN_ID_ARG = "trainId"
		const val TRAIN_NAME_ARG = "trainName"
		const val FROM_ARG = "fromEndpointName"
		const val TO_ARG = "toEndpointName"
		const val TRAIN_ARG = "train"
		const val TARGET_ARG = "target"
		const val VIA_ARG = "via"
		const val ROUTE_ARG = "route"
	}
}

/**
 * One coded in-turn tool rejection as [RejectionRecordingTool] reports it (Issue #1464).
 *
 * @property toolName The rejecting tool's name.
 * @property denial The typed pre-check denial: the rejection's code, with the message the model saw as its
 *   detail.
 * @property subject The command (the tool name), train and endpoints the call named; empty where it named none.
 */
data class RecordedRejection(
	val toolName: String,
	val denial: Denial,
	val subject: ActionSubject
) {
	/** The rejection's legacy code; `null` for a pre-check code new in #1464. */
	val code: RejectionCode? get() = RejectionCode.of(denial.code)
}
