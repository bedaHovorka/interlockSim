/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialSubtype

/**
 * The smallest [Denial] of this code: no blockers, no element, no alternatives, and [detail] as its prose
 * (Issue #1464). For a refusal that knows nothing beyond its code — the legacy [ApplyFailureCode] /
 * [RejectionCode] constructor of [cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome], a cap refusal
 * at apply time. A geometric denial built this way is unclassified (`reason = null`, one candidate).
 *
 * @throws IllegalArgumentException for a [DenialSubtype.STALE] or [DenialSubtype.PRECONDITION_CHANGED] code,
 *   whose denial needs the ticks it was planned and drained at.
 */
fun DenialCode.bareDenial(detail: String = name): Denial =
	when (subtype) {
		DenialSubtype.CONTENTION -> {
			Denial.Contention(this, detail)
		}

		DenialSubtype.GEOMETRIC -> {
			Denial.Geometric(this, detail, reason = null, candidateIndex = null, count = 1)
		}

		DenialSubtype.PLAIN -> {
			Denial.Plain(this, detail)
		}

		DenialSubtype.STALE, DenialSubtype.PRECONDITION_CHANGED -> {
			throw IllegalArgumentException("Denial code $this needs its ticks; it has no bare denial")
		}
	}
