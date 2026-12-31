/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Dispatcher Agent
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The apply-time capacity check of [DispatchDecisionApplier], one for its per-decision path and for the parts of a
 * routed parent. All calls run on the simulation thread. The parameters are those of [DispatchDecisionApplier].
 *
 * @since Issue #1923
 */
internal class LiveCapGuard(
	private val activeTrainCountProvider: (() -> Int)?,
	private val onApplyTimeCapacityRefusal: ((trainId: String) -> AdmissionOutcome.Refused)?,
	private val maxConcurrentTrains: Int
) {
	private val logger = KotlinLogging.logger {}

	/**
	 * The denial of an admission of [train] while the live train count is at the cap, or `null` when the count (or its
	 * absence) lets the admission go on. The refusal's Start side is the loop's gate record (Issue #1627), which checks
	 * the queue first and answers the reason: only a queued train is refused `CAP_EXCEEDED_APPLY`, with the text
	 * [capacityDetail] makes of the live count.
	 */
	fun refusalOf(
		train: String,
		capacityDetail: (liveCount: Int) -> String
	): Denial? {
		val liveCount = activeTrainCountProvider?.invoke() ?: return null
		if (liveCount < maxConcurrentTrains) return null
		val refusal = onApplyTimeCapacityRefusal?.invoke(train) ?: AdmissionOutcome.Refused.CAPACITY_FULL
		logger.debug {
			"ApproveTrain $refusal at apply time: trainId=$train live=$liveCount max=$maxConcurrentTrains — " +
				"admission refused"
		}
		return if (refusal == AdmissionOutcome.Refused.CAPACITY_FULL) {
			Denial.Plain(DenialCode.CAP_EXCEEDED_APPLY, capacityDetail(liveCount))
		} else {
			refusal.denial
		}
	}
}

/** What came of the approval of [train] for the next cycle message: refused with [denial], or admitted for `null`. */
internal fun approvalOutcome(
	train: String,
	denial: Denial?,
	liveCapReached: Boolean,
	correlation: CommandCorrelationMap.CommandAndTick
) = AppliedOutcome.Approved(
	trainId = train,
	admitted = denial == null,
	reason = denial?.let { ApplyFailureCode.of(it.code) },
	id = correlation.id,
	tickIndex = correlation.tickIndex,
	liveCapReached = liveCapReached
)
