/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.onRunAccountingEvent
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Issue #1627 (Goal 9B SP10.5): the production wiring of the dispatcher arm ([ExampleRegistry.applierOf]
 * shape) refuses a full-capacity `approve_train` in
 * [cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier.applyApproveTrain] with
 * [ApplyFailureCode.CAP_EXCEEDED_APPLY] before the applier ever reaches the capacity gate of
 * [ShuntingLoop.approveQueuedTrain], so on its own that gate's wait accounting never fires in production.
 * The applier therefore delegates the refusal's Start side to the loop
 * (`recordCapacityRefusedEntry`: the capacity-refused record, the INFO line and
 * [RunAccountingEvent.RefusedEntryWaitStarted], all still owned by [ShuntingLoop]), and the gate's
 * admission side ends the wait at the eventual approval ([RunAccountingEvent.RefusedEntryWaitEnded]).
 *
 * The run is a real `vyhybna.xml` `ShuntingLoop` at a station capacity of one, wired production-shaped
 * (the same parameter set `ExampleRegistry.applierOf` and the CI twins wire); the control step plays the
 * dispatcher only through posted `approve_train` decisions, never by calling the loop itself, and stops
 * the run once the freed capacity admitted the refused train.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ApplyTimeCapacityRefusalDelegationTest : DispatcherKoinTestBase() {
	@Test
	fun `a full-capacity refusal at the applier records the wait the gate never saw`() {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		context.getInOuts()
		val waitEvents = mutableListOf<RunAccountingEvent>()
		// Registered before run(): the run end reads the waits through this subscription lane.
		context.onRunAccountingEvent { waitEvents += it }

		val loop = ShuntingLoop(context, endTime = END_TIME, maxConcurrentTrains = 1).also { context.setMainProcess(it) }
		val correlationMap = CommandCorrelationMap()
		val queue = ActuatorCommandQueue(correlationMap = correlationMap)
		val outcomeSink = AppliedOutcomeChannel()
		val delegatedTrainIds = mutableListOf<String>()
		val applier =
			DispatchDecisionApplier(
				queue = queue,
				networkActuator = DefaultNetworkActuatorPort(env = context),
				onApproveTrain = loop::approveQueuedTrain,
				activeTrainCountProvider = { loop.getApprovedTrains().size },
				maxConcurrentTrains = loop.stationCapacity,
				// Issue #1627: the production delegation — the apply-time refusal starts the loop's
				// wait record before the applier refuses.
				onApplyTimeCapacityRefusal = { trainId ->
					delegatedTrainIds += trainId
					loop.recordCapacityRefusedEntry(trainId)
				},
				onBlockTransition = loop::incrementBlockTransition,
				onFailedReservation = loop::incrementFailedReservation,
				correlationMap = correlationMap,
				outcomeSink = outcomeSink,
				routeTable = RouteTable.EMPTY
			)
		val playbook = DispatcherPlaybook(context, queue, loop)
		loop.controlStepListener =
			ControlStepListener {
				playbook.play()
				applier.onControlStep()
				playbook.afterDrain()
			}

		context.run()

		val secondId = requireNotNull(playbook.secondId) { "two trains were never queued" }
		assertThat(playbook.capacityFreedAt, name = "the first train left the station").isNotNull()
		assertThat(playbook.stillQueuedAfterFree, name = "the refused train still queued while nobody asked")
			.isNotNull()
			.isTrue()
		assertThat(playbook.approvedAt, name = "the freed capacity admitted the second ask").isNotNull()
		assertThat(playbook.refusedAsks, name = "the second train asked again while full").isGreaterThan(1)

		// The applier's own verdict: a full capacity refuses the approve_train at apply time.
		val outcomes = outcomeSink.drainSince(0L).map { outcome -> outcome as AppliedOutcome.Approved }
		val refusedOutcomes = outcomes.filter { outcome -> !outcome.admitted }
		assertThat(refusedOutcomes.map { it.trainId }.toSet(), "the applier refused the second train")
			.isEqualTo(setOf(secondId))
		assertThat(refusedOutcomes.map { it.reason }.toSet(), "the refusal code")
			.isEqualTo(setOf(ApplyFailureCode.CAP_EXCEEDED_APPLY))
		assertThat(outcomes.any { it.admitted && it.trainId == secondId }, name = "the freed capacity admits it")
			.isTrue()

		// The delegation, not the gate, opened the loop's wait record — only refused asks reached it.
		assertThat(delegatedTrainIds.toSet(), "every delegated refusal names the refused train")
			.isEqualTo(setOf(secondId))
		assertThat(delegatedTrainIds.size, name = "one delegation per refused ask").isEqualTo(refusedOutcomes.size)

		val started =
			waitEvents
				.filterIsInstance<RunAccountingEvent.RefusedEntryWaitStarted>()
				.filter { it.trainId == secondId }
				.single()
		val ended =
			waitEvents
				.filterIsInstance<RunAccountingEvent.RefusedEntryWaitEnded>()
				.filter { it.trainId == secondId }
				.single()
		val refusedAt = requireNotNull(playbook.refusedAt) { "the capacity was never full" }
		val approvedAt = requireNotNull(playbook.approvedAt) { "the freed capacity never admitted the ask" }
		assertThat(started.time, name = "the wait opened at the first refused ask").isEqualTo(refusedAt)
		assertThat(ended.time, name = "the wait closed at the admitting ask").isEqualTo(approvedAt)
		assertThat(ended.time - started.time, name = "a sensible duration").isGreaterThan(0.0)

		val record =
			requireNotNull(context.getMetricsServices().getMetricsCollectionService().runRecord()) {
				"the run ended without a record"
			}
		assertThat(record.refusedEntryWaits, name = "one refused-entry wait").isEqualTo(1)
		assertThat(record.longestRefusedEntryWaitSeconds, name = "the record's longest wait is this wait")
			.isEqualTo(ended.time - started.time)
	}

	/**
	 * The dispatcher the control step plays, mirroring the twin of
	 * `ShuntingLoopRefusedAdmissionTest`: the first train is admitted and given its whole route; the
	 * second keeps asking while the station is full and asks again once the capacity frees.
	 */
	private class DispatcherPlaybook(
		private val context: DefaultSimulationContext,
		private val queue: ActuatorCommandQueue,
		private val loop: ShuntingLoop
	) {
		var firstId: String? = null
		var secondId: String? = null
		var refusedAt: Double? = null
		var refusedAsks = 0
		var capacityFreedAt: Double? = null
		var stillQueuedAfterFree: Boolean? = null
		var approvedAt: Double? = null
		private var firstDestination: String? = null
		private var firstPosted = false
		private var wholeRouteSet = false

		/** Posted before the drain: the first admission once, then the second while it is not admitted. */
		fun play() {
			val now = Process.time()
			if (!firstPosted) {
				val queued = loop.getLatestObservation().queuedTrains
				if (queued.size >= 2) {
					firstId = queued.first().trainId
					// The queue observation drops an admitted train, so the destination is read now.
					firstDestination = queued.first().destinationInOutName
					secondId = queued[1].trainId
					post(requireNotNull(firstId))
					firstPosted = true
				}
				return
			}
			val second = requireNotNull(secondId)
			if (capacityFreedAt == null) {
				if (loop.getApprovedTrains().isEmpty()) {
					capacityFreedAt = now
					stillQueuedAfterFree = loop.getLatestObservation().queuedTrains.any { it.trainId == second }
					post(second)
					return
				}
				if (refusedAt == null) refusedAt = now
				refusedAsks++
				post(second)
				return
			}
			if (approvedAt == null) post(second)
		}

		/** Done after the drain: the first train's whole route, the second ask's stamp, the clean end. */
		fun afterDrain() {
			val now = Process.time()
			val approvedNames = loop.getApprovedTrains().map { it.name }
			if (!wholeRouteSet && firstId in approvedNames) {
				val train = loop.getApprovedTrains().single { it.name == requireNotNull(firstId) }
				val entry = context.getInOuts().single { it.name == train.timetableOriginName }
				val exit = context.getInOuts().single { it.name == requireNotNull(firstDestination) }
				val result =
					context
						.getRoutingServices()
						.getPathReservationService()
						.reservePath(requireNotNull(firstId), entry, exit)
				assertThat(result::class.simpleName, name = "whole route of the first train")
					.isEqualTo(PathReservationService.ReservationResult.Success::class.simpleName)
				wholeRouteSet = true
			}
			if (capacityFreedAt != null && approvedAt == null && requireNotNull(secondId) in approvedNames) {
				approvedAt = now
			}
			if (approvedAt != null) context.stop()
		}

		private fun post(trainId: String) {
			queue.postAll(listOf(DispatchDecision.ApproveTrain(trainId)), ActionAuthor.LLM)
		}
	}

	private companion object {
		const val END_TIME = 600L
	}
}
