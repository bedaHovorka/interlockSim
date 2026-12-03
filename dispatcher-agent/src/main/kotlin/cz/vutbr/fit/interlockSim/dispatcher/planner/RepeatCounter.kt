/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * Counts `repeat`, the consecutive identical refusals of one train (#1463 Q5, KTL 8; Issue #1464).
 *
 * The identity of a refusal is its train, command, endpoints and code ([ActionSubject] plus
 * [cz.vutbr.fit.interlockSim.ports.denial.Denial.code]). Each train keeps its own chain: a refusal equal to the
 * train's previous one counts one more, any other refusal of that train starts again at `1`. Refusals of other
 * trains and outcomes without a denial do not touch the chain. A [DenialCode.STALE_SNAPSHOT] refusal is a pacing
 * outcome, not a dispatcher decision (TSE 6): it gets `0` and leaves the chain alone.
 *
 * Both stages count: [CompositeActionOutcomeSink] stamps the live value onto every outcome it forwards, and the
 * run recorder recounts its `denials[]` events in the snapshot's sorted denial order (#1463 Q6, TSE 8) — by
 * tick, then the commit ones by seq, then the pre-check ones by cycle and action index — with a fresh counter.
 * Thread-safe: the sink is called from the simulation thread and the driver thread.
 */
class RepeatCounter {
	private data class Identity(
		val command: String,
		val from: String,
		val to: String,
		val code: DenialCode
	)

	private val chains = HashMap<String, Pair<Identity, Int>>()

	/** The `repeat` of [outcome], and the train's chain advanced by it; `0` for no denial or a stale one. */
	fun next(outcome: ActionOutcome): Int {
		val code = outcome.denial?.code ?: return 0
		val subject = outcome.subject
		return next(
			subject?.trainId.orEmpty(),
			subject?.command.orEmpty(),
			subject?.from.orEmpty(),
			subject?.to.orEmpty(),
			code
		)
	}

	/** The `repeat` of one refusal by its parts, and the train's chain advanced by it; `0` for a stale one. */
	@Synchronized
	fun next(
		trainId: String,
		command: String,
		from: String,
		to: String,
		code: DenialCode
	): Int {
		if (code == DenialCode.STALE_SNAPSHOT) return 0
		val identity = Identity(command, from, to, code)
		val previous = chains[trainId]
		val repeat = if (previous?.first == identity) previous.second + 1 else 1
		chains[trainId] = identity to repeat
		return repeat
	}
}
