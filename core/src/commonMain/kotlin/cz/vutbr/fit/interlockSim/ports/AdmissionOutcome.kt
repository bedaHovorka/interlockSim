/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * What came of an approval of a queued train (`ShuntingLoop.approveQueuedTrain`).
 *
 * @since Issue #1923
 */
sealed interface AdmissionOutcome {
	/** The train left the queue and was admitted. */
	data object Admitted : AdmissionOutcome

	/** Nobody was admitted and nothing changed. The queue is checked before the capacity. */
	enum class Refused(
		private val code: DenialCode,
		private val detail: String
	) : AdmissionOutcome {
		/** The train was admitted before and has not left: the approval repeats an earlier one. */
		ALREADY_ADMITTED(DenialCode.APPROVE_REJECTED, "already admitted; approve only queued trains"),

		/** No train of that name is queued or admitted: an unknown train, or one that has left. */
		NOT_QUEUED(DenialCode.APPROVE_REJECTED, "not in the queue"),

		/** The train is queued and the station is at its capacity; the train stays queued. */
		CAPACITY_FULL(DenialCode.CAP_EXCEEDED_APPLY, "the station is at capacity");

		/** The typed denial of this refusal. */
		val denial: Denial get() = Denial.Plain(code, detail)
	}
}
