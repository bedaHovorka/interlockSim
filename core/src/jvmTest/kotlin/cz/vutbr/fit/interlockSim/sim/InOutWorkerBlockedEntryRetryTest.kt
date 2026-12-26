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
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.SimulationProcessFactory
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.runShuntingLoop
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * Issue #1627 (Goal 9B SP10.5): on the `ShuntingLoop` path an [InOutWorker] whose entry route is refused as
 * `AllPathsBlocked` (a blocked route) treats the refusal as a normal retry: the train waits at its InOut, is tried
 * again when the entry path frees, enters and exits; the run is not ended, nothing is logged at ERROR, one INFO line
 * names the wait, and the run record counts it as a refused-entry wait.
 *
 * The refusal is injected for the first train that asks, on Červený Újezd (`cerveny_ujezd.xml`), for [BLOCKED_FOR]
 * seconds; during that window the entry path also reads as unavailable, as a blocked route does.
 */
@Tag("integration-test")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class InOutWorkerBlockedEntryRetryTest : KoinTestBase() {
	private val rootLogger: Logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private lateinit var appender: ListAppender<ILoggingEvent>
	private var originalLevel: Level? = null
	private val loopLogger: Logger = LoggerFactory.getLogger("cz.vutbr.fit.interlockSim.sim.InOutWorker") as Logger
	private var originalLoopLevel: Level? = null
	private val errorStops = mutableListOf<Throwable>()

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

	/** Shared by the workers' windows: the latched train and its refusal instants. */
	private class BlockedState(
		private val blockedFor: Double = BLOCKED_FOR
	) {
		var train: String? = null
		val refusals = mutableListOf<Double>()

		fun blocking(): Boolean {
			val first = refusals.firstOrNull() ?: return false
			return Process.time() < first + blockedFor
		}
	}

	private class BlockedWindow(
		private val real: PathReservationService,
		private val state: BlockedState
	) : PathReservationService by real {
		override fun reservePathToAnyNextSemaphore(
			trainId: String,
			start: DynamicPathSeparator,
			next: TrackSection
		): ReservationResult {
			if (state.train == null) state.train = trainId
			if (trainId != state.train || (state.refusals.isNotEmpty() && !state.blocking())) {
				return real.reservePathToAnyNextSemaphore(trainId, start, next)
			}
			state.refusals += Process.time()
			return ReservationResult.AllPathsBlocked(attemptedPaths = 1)
		}

		override fun isPathToAnyNextSemaphoreAvailable(
			start: PathSeparator,
			next: TrackSection?
		): Boolean = !state.blocking() && real.isPathToAnyNextSemaphoreAvailable(start, next)
	}

	@Test
	fun aBlockedEntryRouteIsRetriedWhenThePathFreesAndCountedAsAWait() {
		val state = BlockedState()
		val context = loadCervenyUjezd(state)
		val exits = mutableMapOf<String, Double>()
		context.onTrainJourneyEvent { if (it is TrainJourneyEvent.Exited) exits[it.trainId] = it.time }

		runShuntingLoop(context, END_TIME)

		val trainId = requireNotNull(state.train) { "no train asked for its entry route" }
		assertThat(state.refusals, name = "refused once, then the path read as blocked until it freed").hasSize(1)
		assertThat(errorStops, name = "no errorStop").isEmpty()
		val messages = appender.list.map { it.level to it.formattedMessage }
		assertThat(messages.filter { it.first == Level.ERROR }, name = "no ERROR").isEmpty()
		assertThat(messages.filter { "[FATAL]" in it.second }, name = "no FATAL").isEmpty()
		val trainNamed = Regex("${Regex.escape(trainId)}(?!\\d)")
		assertThat(
			messages.filter { it.first == Level.INFO && "refused entry" in it.second && trainNamed.containsMatchIn(it.second) },
			name = "one INFO line for the wait"
		).hasSize(1)
		val exit = requireNotNull(exits[trainId]) { "the refused train never exited" }
		assertThat(exit, name = "it exited after the window").isGreaterThan(state.refusals.first() + BLOCKED_FOR)
		assertThat(exit, name = "before the end time").isLessThan(END_TIME.toDouble())

		val record = requireNotNull(context.getMetricsServices().getRunRecordSource().runRecord())
		assertThat(record.refusedEntryWaits, name = "one refused-entry wait").isEqualTo(1)
		assertThat(record.longestRefusedEntryWaitSeconds, name = "it lasted the window")
			.isGreaterThanOrEqualTo(BLOCKED_FOR)
		assertThat(record.refusedEntriesAtRunEnd, name = "nobody refused at the run end").isEmpty()
		assertThat(record.entryFailures, name = "a wait is no entry failure").isEqualTo(0)
	}

	/**
	 * Issue #1627: the plain park behind `pathFree` also tripped by a queue-head change. The control step
	 * plays a dispatcher that grants the head train's entry route directly ("a grant booked without this
	 * reservation attempt") while the injected window still reads the path blocked — the probe stays false
	 * over the train's own freshly granted blocks — and the train then departs. The refused-entry wait must
	 * end at the departure, not as late as the park's `pathFree` wake (the window's end), which would
	 * inflate `longestRefusedEntryWaitSeconds` with the train's whole post-grant travel.
	 */
	@Test
	fun aDispatcherGrantMidParkEndsTheRefusedEntryWaitAtTheDeparture() {
		val state = BlockedState(blockedFor = DISPATCHER_BLOCKED_FOR)
		val context = loadCervenyUjezd(state)
		val exits = mutableMapOf<String, Double>()
		context.onTrainJourneyEvent { if (it is TrainJourneyEvent.Exited) exits[it.trainId] = it.time }
		val waitEvents = mutableListOf<RunAccountingEvent>()
		context.onRunAccountingEvent { waitEvents += it }
		var grantedAt: Double? = null
		var leftQueueAt: Double? = null

		runShuntingLoop(context, GRANT_END_TIME, maxTrains = 1) { loop ->
			val wired = requireNotNull(loop.controlStepListener) { "runShuntingLoop did not install a listener" }
			loop.controlStepListener =
				ControlStepListener {
					wired.onControlStep()
					val trainId = state.train ?: return@ControlStepListener
					val inOuts = context.getInOuts()
					val now = Process.time()
					if (grantedAt != null &&
						leftQueueAt == null &&
						inOuts.none { (context.getWorkerFor(it).getQueqe().first() as? Train)?.name == trainId }
					) {
						leftQueueAt = now
					}
					val entry =
						inOuts.firstOrNull { inOut ->
							(context.getWorkerFor(inOut).getQueqe().first() as? Train)?.name == trainId
						} ?: return@ControlStepListener
					if (grantedAt == null && state.refusals.isNotEmpty()) {
						// The dispatcher's mid-park grant: the same entry the worker's own attempts are refused at.
						assertReservationSuccess(
							context.getRoutingServices().getPathReservationService().reservePathToAnyNextSemaphore(trainId, entry)
						)
						grantedAt = now
					}
				}
		}

		val trainId = requireNotNull(state.train) { "no train asked for its entry route" }
		val granted = requireNotNull(grantedAt) { "the dispatcher never granted the entry mid-park" }
		val leftQueue = requireNotNull(leftQueueAt) { "the granted train never left the InOut queue" }
		assertThat(state.refusals, "the worker refused the entry once, then the dispatcher granted").hasSize(1)
		val started =
			waitEvents
				.filterIsInstance<RunAccountingEvent.RefusedEntryWaitStarted>()
				.filter { it.trainId == trainId }
				.single()
		val ended =
			waitEvents
				.filterIsInstance<RunAccountingEvent.RefusedEntryWaitEnded>()
				.filter { it.trainId == trainId }
				.single()
		assertThat(started.time, "the wait opened at the refusal").isEqualTo(state.refusals.first())
		assertThat(leftQueue, "the departure follows the grant").isGreaterThanOrEqualTo(granted)
		assertThat(ended.time, "the wait ended at the departure, not at the park's later wake")
			.isLessThanOrEqualTo(leftQueue + 1.0)
		assertThat(requireNotNull(exits[trainId]) { "the train left the station inside the run" })
			.isLessThan(GRANT_END_TIME.toDouble())

		val record = requireNotNull(context.getMetricsServices().getRunRecordSource().runRecord())
		assertThat(record.refusedEntryWaits, "one refused-entry wait").isEqualTo(1)
		assertThat(record.longestRefusedEntryWaitSeconds, "the closed wait's duration")
			.isEqualTo(ended.time - started.time)
	}

	private fun loadCervenyUjezd(state: BlockedState): DefaultSimulationContext {
		val defaults = DefaultSimulationProcessFactory()
		val processFactory =
			object : SimulationProcessFactory by defaults {
				override fun createInOutWorker(
					env: SimulationEnvironment,
					inOut: DynamicInOut
				): InOutWorker {
					val recording =
						object : SimulationEnvironment by env {
							override fun errorStop(error: Throwable) {
								errorStops += error
								env.errorStop(error)
							}
						}
					val real = env.getRoutingServices().getPathReservationService()
					return InOutWorker(recording, inOut, pathReservationService = BlockedWindow(real, state))
				}
			}
		return CommonTestFixtures.parseSimulationContext(NetworkResources.CERVENY_UJEZD_XML, processFactory).tracked()
	}

	private companion object {
		const val END_TIME = 300L

		/** Seconds the injected blocked route lasts from its first refusal. */
		const val BLOCKED_FOR = 20.0

		/**
		 * Seconds the injected blocked route lasts in the mid-park grant test: the window outlasts the
		 * whole remaining journey, so the plain park's wake (`pathFree`) never returns while the train the
		 * wait bookkeeps has already left the queue on the dispatcher's grant.
		 */
		const val DISPATCHER_BLOCKED_FOR = 240.0

		/** The end time of the mid-park grant test: long enough for the whole delayed journey. */
		const val GRANT_END_TIME = 600L
	}
}
