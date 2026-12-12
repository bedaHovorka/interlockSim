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
	private class BlockedState {
		var train: String? = null
		val refusals = mutableListOf<Double>()

		fun blocking(): Boolean {
			val first = refusals.firstOrNull() ?: return false
			return Process.time() < first + BLOCKED_FOR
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
	}
}
