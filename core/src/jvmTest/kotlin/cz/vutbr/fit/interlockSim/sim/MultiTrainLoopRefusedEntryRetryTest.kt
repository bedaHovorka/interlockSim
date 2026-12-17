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
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.single
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.sim.metrics.RunEndSummary
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * Issue #1627 (Goal 9B SP10.5): on `MultiTrainLoop` a refused entry is a normal retry, not an error.
 *
 * - A train refused on a retryable result is retried on a release, does not end the run, and logs no ERROR: one INFO
 *   line per wait, at its first refusal. The run record counts the wait and its length, and no entry failure.
 * - The attempt cap ([MultiTrainLoop] `maxEntryAttempts`) counts releases, not duration: many releases in a short time
 *   use it up, few releases over a long time do not.
 */
class MultiTrainLoopRefusedEntryRetryTest : CommonKoinTestBase() {
	private companion object {
		const val TRAIN_LENGTH: Double = 20.0
		const val CAP: Int = 5
	}

	private val rootLogger: Logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private lateinit var appender: ListAppender<ILoggingEvent>
	private var originalLevel: Level? = null

	@BeforeEach
	fun attachAppender() {
		appender = ListAppender<ILoggingEvent>().also { it.start() }
		originalLevel = rootLogger.level
		rootLogger.level = Level.INFO
		rootLogger.addAppender(appender)
	}

	@AfterEach
	fun detachAppender() {
		rootLogger.detachAppender(appender)
		rootLogger.level = originalLevel
	}

	/** Answers `AllPathsBlocked` to the first [refusals] calls, then the real service; records every call time. */
	private class RefusingFirstCalls(
		private val real: PathReservationService,
		private val refusals: Int
	) : PathReservationService by real {
		val callTimes: MutableList<Double> = mutableListOf()

		override fun reservePath(
			trainId: String,
			start: DynamicPathSeparator,
			target: DynamicPathSeparator,
			maxDepth: Int
		): PathReservationService.ReservationResult {
			callTimes += currentSimulationTime()
			return if (callTimes.size <= refusals) {
				PathReservationService.ReservationResult.AllPathsBlocked(attemptedPaths = 1)
			} else {
				real.reservePath(trainId, start, target, maxDepth)
			}
		}
	}

	private class Run(
		val ctx: DefaultSimulationContext,
		val loop: MultiTrainLoop,
		val service: RefusingFirstCalls
	) {
		fun summary(): RunEndSummary = ctx.getMetricsServices().getMetricsCollectionService().runEndSummary()
	}

	private fun runOneTrain(
		refusals: Int,
		releaseTimes: List<Double>,
		endTime: Long,
		maxEntryAttempts: Int = CAP
	): Run {
		val ctx = TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = true).tracked()
		ctx.getInOuts()
		val service = RefusingFirstCalls(ctx.getRoutingServices().getPathReservationService(), refusals)
		val loop =
			ReleasingMultiTrainLoop(
				ctx,
				endTime = endTime,
				trainSpecs = listOf(MultiTrainLoop.TrainSpec("A", "B", inTime = 0.0, length = TRAIN_LENGTH)),
				pathReservationService = service,
				maxEntryAttempts = maxEntryAttempts,
				releaseTimes = releaseTimes
			)
		ctx.setMainProcess(loop)
		ctx.run()
		return Run(ctx, loop, service)
	}

	private fun refusalInfos(): List<String> =
		appender.list
			.filter { it.level == Level.INFO && "refused entry" in it.formattedMessage }
			.map { it.formattedMessage }

	private fun errors(): List<String> =
		appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage } +
			appender.list.map { it.formattedMessage }.filter { "[FATAL]" in it }

	@Test
	fun aRefusedEntryIsRetriedOnReleasesThenEntersWithOneInfoLineAndNoError() {
		val run = runOneTrain(refusals = 3, releaseTimes = listOf(10.0, 20.0, 30.0), endTime = 200L)

		// The first attempt and one retry per release; the third release's retry is granted.
		assertThat(run.service.callTimes.drop(1), name = "retries at the release times").containsExactly(10.0, 20.0, 30.0)
		assertThat(run.loop.getEntryFailures(), name = "no entry failure").isEmpty()
		assertThat(run.loop.getTrainsExited(), name = "the refused train still entered and exited").isEqualTo(1)
		assertThat(errors(), name = "no ERROR and no FATAL").isEmpty()
		assertThat(refusalInfos(), name = "one INFO line per wait").hasSize(1)

		val summary = run.summary()
		assertThat(summary.refusedEntryWaits, name = "one refused-entry wait").isEqualTo(1)
		assertThat(summary.longestRefusedEntryWaitSeconds, name = "from the first refusal to the grant")
			.isEqualTo(30.0 - run.service.callTimes.first())
		assertThat(summary.entryFailures, name = "a wait is no entry failure").isEqualTo(0)
		assertThat(summary.stall, name = "no stall").isEqualTo(null)
	}

	@Test
	fun aWaitThatLastsToTheRunEndIsMeasuredUpToItAndDoesNotEndTheRun() {
		val run = runOneTrain(refusals = Int.MAX_VALUE, releaseTimes = listOf(10.0), endTime = 100L)

		assertThat(run.loop.getWaitingTrainNames(), name = "still waiting at the run end").hasSize(1)
		assertThat(run.loop.getEntryFailures(), name = "no entry failure").isEmpty()
		assertThat(errors(), name = "no ERROR and no FATAL").isEmpty()
		val summary = run.summary()
		assertThat(summary.endTimeReached, name = "the end time ended the run").isEqualTo(true)
		assertThat(summary.refusedEntryWaits).isEqualTo(1)
		assertThat(summary.longestRefusedEntryWaitSeconds)
			.isEqualTo(requireNotNull(summary.endTime) - run.service.callTimes.first())
	}

	/** The cap counts releases: [CAP] attempts are used up by releases half a second apart, within three seconds. */
	@Test
	fun manyReleasesInAShortTimeUseUpTheCap() {
		val releases = List(10) { 0.5 * (it + 1) }
		val run = runOneTrain(refusals = Int.MAX_VALUE, releaseTimes = releases, endTime = 60L)

		val failure = run.loop.getEntryFailures().single()
		assertThat(failure.kind).isEqualTo(MultiTrainLoop.EntryFailureKind.ATTEMPTS_EXHAUSTED)
		assertThat(failure.attempts).isEqualTo(CAP)
		assertThat(run.service.callTimes, name = "one call per attempt").hasSize(CAP)
		assertThat(
			run.service.callTimes
				.drop(1)
				.all { it in releases },
			name = "every retry at a release"
		).isEqualTo(true)
		assertThat(failure.simTime, name = "the cap was hit at the last attempt").isEqualTo(run.service.callTimes.last())
		assertThat(failure.simTime - run.service.callTimes.first(), name = "within a few seconds of the first refusal")
			.isLessThanOrEqualTo(releases.last())
		assertThat(run.summary().refusedEntryWaits, name = "the failure ends the wait").isEqualTo(1)
	}

	/** The cap counts releases: four releases over hours leave the cap of five unused, however long the train waits. */
	@Test
	fun fewReleasesOverALongTimeDoNotUseUpTheCap() {
		val run = runOneTrain(refusals = Int.MAX_VALUE, releaseTimes = listOf(1000.0, 2000.0, 3000.0), endTime = 4000L)

		assertThat(run.service.callTimes, name = "the first attempt and one per release").hasSize(CAP - 1)
		assertThat(run.loop.getEntryFailures(), name = "the cap was not reached").isEmpty()
		assertThat(run.loop.getWaitingTrainNames(), name = "the train still waits for a release").hasSize(1)
		assertThat(errors(), name = "no ERROR and no FATAL").isEmpty()
	}
}
