/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * Issue #1627 (Goal 9B SP10.5): the capacity gate of `approve_train` (ADR part 1b E8,
 * [ShuntingLoop.approveQueuedTrain]) refuses an admission for a reason that passes. The refusal is a normal retry,
 * not an error: one INFO line per wait and no WARN or ERROR, the run record counts the wait, and the kernel does
 * not re-issue the refused `approve_train` by itself once the capacity frees: the train stays queued until the
 * dispatcher asks again.
 *
 * The loop runs `vyhybna.xml` with a station capacity of one and no dispatcher; the control step plays the
 * dispatcher.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ShuntingLoopRefusedAdmissionTest : KoinTestBase() {
	private val rootLogger: Logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private lateinit var appender: ListAppender<ILoggingEvent>
	private var originalLevel: Level? = null
	private val loopLogger: Logger = LoggerFactory.getLogger("cz.vutbr.fit.interlockSim.sim.ShuntingLoop") as Logger
	private var originalLoopLevel: Level? = null

	@BeforeEach
	fun attachAppender() {
		appender = ListAppender<ILoggingEvent>().also { it.start() }
		originalLevel = rootLogger.level
		rootLogger.level = Level.INFO
		rootLogger.addAppender(appender)
		// logback-test.xml keeps this logger at WARN; the INFO line of a refused entry is under test.
		originalLoopLevel = loopLogger.level
		loopLogger.level = Level.INFO
	}

	@AfterEach
	fun detachAppender() {
		rootLogger.detachAppender(appender)
		rootLogger.level = originalLevel
		loopLogger.level = originalLoopLevel
	}

	/** The dispatcher the control step plays, and what it saw. */
	private class Dispatcher(
		private val loop: ShuntingLoop,
		private val context: cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
	) {
		var first: String? = null
		var second: String? = null
		var refusedAt: Double? = null
		var capacityFreedAt: Double? = null
		var stillQueuedAfterFree: Boolean? = null
		var approvedAt: Double? = null

		fun onControlStep() {
			val now = Process.time()
			val queued = loop.getLatestObservation().queuedTrains
			val firstId = first
			if (firstId == null) {
				if (queued.size < 2) return
				admitWithWholeRoute(queued.first().trainId, queued.first().destinationInOutName)
				second = queued[1].trainId
				// The station is at its capacity of one: the gate refuses, on two control steps in a row.
				loop.approveQueuedTrain(queued[1].trainId)
				refusedAt = now
				return
			}
			val secondId = requireNotNull(second)
			if (capacityFreedAt == null) {
				// The refused train asks again while the station is still full: the same wait goes on.
				if (now < requireNotNull(refusedAt) + REASK_AFTER) loop.approveQueuedTrain(secondId)
				if (loop.getApprovedTrains().isEmpty()) capacityFreedAt = now
				return
			}
			if (approvedAt == null && now >= requireNotNull(capacityFreedAt) + QUIET_SECONDS) {
				// The kernel did not admit the refused train by itself while nobody asked.
				stillQueuedAfterFree = queued.any { it.trainId == secondId } && loop.getApprovedTrains().isEmpty()
				loop.approveQueuedTrain(secondId)
				approvedAt = now
				context.stop()
			}
		}

		/** Approves [trainId] and sets its whole route to [destination], so it runs out of the station alone. */
		private fun admitWithWholeRoute(
			trainId: String,
			destination: String
		) {
			loop.approveQueuedTrain(trainId)
			val train = loop.getApprovedTrains().single()
			val entry = context.getInOuts().single { it.name == train.timetableOriginName }
			val exit = context.getInOuts().single { it.name == destination }
			val result = context.getRoutingServices().getPathReservationService().reservePath(trainId, entry, exit)
			assertThat(result::class.simpleName, name = "whole route of the first train")
				.isEqualTo(PathReservationService.ReservationResult.Success::class.simpleName)
			first = trainId
		}
	}

	@Test
	fun `a capacity refusal is a quiet retry that the kernel never re-issues`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = ShuntingLoop(context, endTime = END_TIME, maxConcurrentTrains = 1).also { context.setMainProcess(it) }
		val dispatcher = Dispatcher(loop, context)
		loop.controlStepListener = ControlStepListener { dispatcher.onControlStep() }

		context.run()

		val secondId = requireNotNull(dispatcher.second) { "two trains were never queued" }
		assertThat(dispatcher.capacityFreedAt, name = "the first train left the station").isNotNull()
		assertThat(dispatcher.stillQueuedAfterFree, name = "the refused train still queued while nobody asked")
			.isNotNull()
			.isTrue()
		assertThat(loop.getApprovedTrains().map { it.name }, name = "the second ask admitted it")
			.isEqualTo(listOf(secondId))

		val messages = appender.list.map { it.level to it.formattedMessage }
		assertThat(messages.filter { it.first == Level.INFO && "refused entry" in it.second && secondId in it.second })
			.hasSize(1)
		assertThat(messages.filter { it.first.isGreaterOrEqual(Level.WARN) && "capacity" in it.second }, name = "no WARN")
			.isEmpty()
		assertThat(messages.filter { it.first == Level.ERROR }, name = "no ERROR").isEmpty()

		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.refusedEntryWaits, name = "one refused-entry wait").isEqualTo(1)
		assertThat(summary.longestRefusedEntryWaitSeconds, name = "from the refusal to the admission")
			.isEqualTo(requireNotNull(dispatcher.approvedAt) - requireNotNull(dispatcher.refusedAt))
	}

	@Test
	fun `the loop says what came of an approval and checks the queue before the capacity`() {
		val context = loadVyhybnaContext(warmUpDynamicWrappers = true).tracked()
		val loop = ShuntingLoop(context, endTime = END_TIME, maxConcurrentTrains = 1).also { context.setMainProcess(it) }
		val outcomes = mutableListOf<AdmissionOutcome>()
		loop.controlStepListener =
			ControlStepListener {
				val queued = loop.getLatestObservation().queuedTrains.map { it.trainId }
				if (queued.size >= 2) {
					outcomes += loop.approveQueuedTrain("nobody")
					outcomes += loop.approveQueuedTrain(queued[0])
					// The station is full now.
					outcomes += loop.approveQueuedTrain(queued[0])
					outcomes += loop.approveQueuedTrain("nobody")
					outcomes += loop.approveQueuedTrain(queued[1])
					outcomes += loop.recordCapacityRefusedEntry(queued[0])
					outcomes += loop.recordCapacityRefusedEntry("nobody")
					outcomes += loop.recordCapacityRefusedEntry(queued[1])
					context.stop()
				}
			}

		context.run()

		assertThat(outcomes).containsExactly(
			AdmissionOutcome.Refused.NOT_QUEUED,
			AdmissionOutcome.Admitted,
			AdmissionOutcome.Refused.ALREADY_ADMITTED,
			AdmissionOutcome.Refused.NOT_QUEUED,
			AdmissionOutcome.Refused.CAPACITY_FULL,
			AdmissionOutcome.Refused.ALREADY_ADMITTED,
			AdmissionOutcome.Refused.NOT_QUEUED,
			AdmissionOutcome.Refused.CAPACITY_FULL
		)
		val summary = context.getMetricsServices().getMetricsCollectionService().runEndSummary()
		assertThat(summary.refusedEntryWaits, name = "only the queued train waits").isEqualTo(1)
	}

	private companion object {
		const val END_TIME = 600L

		/** Seconds the refused train keeps asking while the station is full. */
		const val REASK_AFTER = 6.0

		/** Control steps of seconds the test waits, once the capacity freed, before it asks again. */
		const val QUIET_SECONDS = 10.0
	}
}
