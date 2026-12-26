/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Simulation Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.each
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContextFactory
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.SimulationProcessFactory
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.core.PathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackSection
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NavigationDecoratingContext
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import cz.vutbr.fit.interlockSim.testutil.runShuntingLoop
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.test.inject
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

/**
 * Issue #1295: a refused entry-path setup in [InOutWorker] must not kill the run when the refusal
 * is recoverable, and must still stop it when it is a real invariant violation.
 *
 * Issue #1457 widened "recoverable" to every [ReservationResult.NonContiguousStart]: the train waits
 * at its InOut whether it still holds a stale reservation of its own (non-empty
 * [PathReservationService.getReservedBlocks]) or holds nothing. The worker records the denial once,
 * re-tries every [InOutWorker.STALE_ORIGIN_RETRY_SECONDS] of simulated time until the entry route is
 * granted, and logs one WARNING per train once the wait passes
 * [InOutWorker.STALE_ORIGIN_MAX_WAIT_SECONDS]; it no longer stops the run there (the former FATAL pins
 * below are converted, not deleted). The episode also ends without a WARNING when its premise turns
 * void by other means: the stale holding was replaced by a usable entry grant from this InOut, or the
 * train stops heading the queue (round-4 arms, tested below). [ReservationResult.GeometricallyImpossible]
 * stays FATAL.
 */
@Tag("integration-test")
@DisplayName("InOutWorker waits out a non-contiguous origin and keeps FATAL otherwise (Issues #1295, #1457)")
class InOutWorkerStaleOriginTest : KoinTestBase() {
	private val editingContextFactory: JvmEditingContextFactory by inject()

	/** Every `errorStop` that reached a worker's or a train's environment, with its simulation time. */
	private val errorStops = mutableListOf<Pair<Double, Throwable>>()

	private val rootLogger: Logger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
	private lateinit var appender: ListAppender<ILoggingEvent>

	@BeforeEach
	fun attachAppender() {
		appender = ListAppender<ILoggingEvent>().also { it.start() }
		rootLogger.addAppender(appender)
	}

	@AfterEach
	fun detachAppender() {
		rootLogger.detachAppender(appender)
	}

	/** The WARNING lines the worker logged for the non-contiguous wait (Issue #1457). */
	private fun refusalWarnings(): List<String> =
		appender.list
			.filter { it.level == Level.WARN && EntryRefusalKind.NON_CONTIGUOUS.text in it.formattedMessage }
			.map { it.formattedMessage }

	/** The simulation time a worker log line starts with. */
	private fun simTimeOf(line: String): Double = line.substringBefore(' ').toDouble()

	/** The InOut a worker log line names (`... InOut X - ...`). */
	private fun inOutOf(line: String): String = line.substringAfter("InOut ").substringBefore(" -")

	/**
	 * Issue #1457: every InOut whose head train was refused logs exactly one threshold WARNING, at the
	 * 120 s bound counted from that InOut's first refusal (each refused head train is its own train).
	 */
	private fun assertWarnedOncePerRefusedInOutAtTheBound(firstRefusalAt: Map<String, Double>) {
		val warnings = refusalWarnings()
		assertThat(warnings.map(::inOutOf).sorted(), "one WARNING per refused InOut; WARN lines: $warnings")
			.isEqualTo(firstRefusalAt.keys.sorted())
		for (line in warnings) {
			assertThat(simTimeOf(line) - firstRefusalAt.getValue(inOutOf(line)), line)
				.isBetween(InOutWorker.STALE_ORIGIN_MAX_WAIT_SECONDS, InOutWorker.STALE_ORIGIN_MAX_WAIT_SECONDS + 2.0)
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("a queued train holding a stale wrong-origin route enters once the reservation expires")
	fun staleWrongOriginReservationDelaysTheEntryInsteadOfEndingTheRun() {
		val context = loadContext { env, inOut, real -> InOutWorker(env, inOut, pathReservationService = real) }
		val decorated =
			NavigationDecoratingContext(context, context.getRoutingServices().getTrainNavigationService()) {
				errorStops += Process.time() to it
			}
		val navigation = context.getRoutingServices().getTrainNavigationService()
		val reservations = context.getRoutingServices().getPathReservationService()

		var delayedTrainId: String? = null
		var entryInOut: DynamicInOut? = null
		var entryWorker: InOutWorker? = null
		var denialSeenAt: Double? = null
		var entryReservedAt: Double? = null
		var approvedSeen = false
		var exitedAt: Double? = null

		val loop =
			runShuntingLoop(context, END_TIME, env = decorated) { loop ->
				val wired = requireNotNull(loop.controlStepListener) { "runShuntingLoop did not install a listener" }
				loop.controlStepListener =
					ControlStepListener {
						if (delayedTrainId == null) {
							seedStaleWrongOriginRoute(loop, context, reservations)?.let { (id, entry, worker) ->
								delayedTrainId = id
								entryInOut = entry
								entryWorker = worker
							}
						}
						wired.onControlStep()
						val trainId = delayedTrainId ?: return@ControlStepListener
						val now = Process.time()
						if (denialSeenAt == null && requireNotNull(entryWorker).staleOriginDenials == 1) {
							denialSeenAt = now
						}
						if (entryReservedAt == null && navigation.isPathReservedForTrain(trainId, requireNotNull(entryInOut))) {
							entryReservedAt = now
						}
						val approved = loop.getApprovedTrains().any { it.name == trainId }
						if (approved) approvedSeen = true
						if (approvedSeen && !approved && exitedAt == null) exitedAt = now
					}
			}

		assertThat(errorStops, "no errorStop may end the run").isEmpty()
		assertThat(refusalWarnings(), "a wait below the threshold logs no WARNING").isEmpty()
		assertThat(delayedTrainId, "a queued train must have been seeded").isNotNull()
		val deniedAt = requireNotNull(denialSeenAt) { "the stale-origin denial was never recorded" }
		val reservedAt = requireNotNull(entryReservedAt) { "the delayed train never got its entry route" }
		assertThat(reservedAt).isGreaterThan(deniedAt)
		// Round-1 PR-body review note: one retry period must really elapse between the recorded
		// denial and the entry grant — the episode's hold is not a no-op.
		assertThat(reservedAt - deniedAt).isGreaterThanOrEqualTo(InOutWorker.STALE_ORIGIN_RETRY_SECONDS)
		assertThat(requireNotNull(entryWorker).staleOriginDenials, "one denial per episode").isEqualTo(1)
		assertThat(loop.getTrainsExited()).isGreaterThanOrEqualTo(1)
		assertThat(requireNotNull(exitedAt) { "the delayed train never exited" }).isLessThan(END_TIME.toDouble())
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("GeometricallyImpossible still stops the run at the first refusal")
	fun geometricallyImpossibleStaysFatal() {
		var firstRefusalAt: Double? = null
		val context =
			loadContext { env, inOut, real ->
				InOutWorker(
					env,
					inOut,
					pathReservationService =
						refusing(real) {
							if (firstRefusalAt == null) firstRefusalAt = Process.time()
							ReservationResult.GeometricallyImpossible(
								"injected by the test",
								PathReservationService.GeometricFailure(
									GeometricReason.REAR_FACING_START,
									0,
									null,
									emptyList(),
									"injected by the test"
								)
							)
						}
				)
			}

		runShuntingLoop(context, END_TIME)

		val (stoppedAt, error) = errorStops.single()
		assertThat(error).isInstanceOf(SimulationException::class)
		assertThat(stoppedAt).isEqualTo(requireNotNull(firstRefusalAt))
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("NonContiguousStart with no reservation held waits with simulated time advancing (Issue #1457)")
	fun nonContiguousStartWithoutHeldBlocksWaitsWithSimulatedTimeAdvancing() {
		// Issue #1457 converted this pin: it asserted the FATAL errorStop at the first refusal.
		val refusalTimesByInOut = mutableMapOf<String, MutableList<Double>>()
		val context =
			loadContext { env, inOut, real ->
				InOutWorker(
					env,
					inOut,
					pathReservationService =
						refusing(real) {
							refusalTimesByInOut.getOrPut(inOut.name) { mutableListOf() } += Process.time()
							ReservationResult.NonContiguousStart(inOut.name, "injected by the test")
						}
				)
			}

		runShuntingLoop(context, END_TIME)

		assertThat(errorStops, "a non-contiguous refusal must not stop the run").isEmpty()
		assertThat(refusalTimesByInOut.keys, "some InOut refused its head train").isNotEmpty()
		for ((name, refusalTimes) in refusalTimesByInOut) {
			assertThat(refusalTimes.size, "the refusal at $name is re-attempted").isGreaterThan(2)
			assertThat(refusalTimes.zipWithNext { a, b -> b - a }, "simulated time advances between attempts at $name")
				.each { it.isGreaterThanOrEqualTo(InOutWorker.STALE_ORIGIN_RETRY_SECONDS) }
			assertThat(refusalTimes.last(), "the wait at $name lasts to the end time")
				.isGreaterThanOrEqualTo(END_TIME - 2 * InOutWorker.STALE_ORIGIN_RETRY_SECONDS)
		}
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("a stale reservation that never expires logs one WARNING at the 120 s bound and the run goes on")
	fun staleReservationThatNeverExpiresWarnsOnceAtTheBound() {
		// Issue #1457 converted this pin: it asserted the FATAL errorStop at the 120 s bound.
		val firstRefusalAt = mutableMapOf<String, Double>()
		val heldBlock = mockk<DynamicTrackBlock>()
		val context =
			loadContext { env, inOut, real ->
				val refusingService =
					refusing(real) {
						val _ = firstRefusalAt.getOrPut(inOut.name) { Process.time() }
						ReservationResult.NonContiguousStart(inOut.name, "injected by the test")
					}
				InOutWorker(
					env,
					inOut,
					pathReservationService =
						object : PathReservationService by refusingService {
							override fun getReservedBlocks(trainId: String): List<DynamicTrackBlock> = listOf(heldBlock)
						}
				)
			}

		val loop = runShuntingLoop(context, END_TIME)

		assertThat(errorStops, "the bound is a WARNING threshold, not a stop").isEmpty()
		assertWarnedOncePerRefusedInOutAtTheBound(firstRefusalAt)
		assertThat(InOutWorker.STALE_ORIGIN_MAX_WAIT_SECONDS).isEqualTo(120.0)
		assertThat(loop.getTrainsExited(), "the refused InOut keeps its train").isEqualTo(0)
	}

	/**
	 * Issue #1295 review fix: after the first denial the entry path stays unavailable (another train
	 * blocks it), so the worker can no longer re-attempt the reservation — and with the bare
	 * `waitUntil(pathFree)` the denial-driven deadline check could never run again, parking the
	 * worker past the episode's 120 s bound. The threshold must stay armed and fire at the bound
	 * exactly as when further denials keep arriving (the test above); since Issue #1457 it logs the
	 * one WARNING instead of stopping the run. Ordinary contention
	 * without a stale-origin episode stays on the plain `waitUntil` and must remain untimed-out —
	 * that branch is what the healthy scenarios in this file already cover, since every run here
	 * starts with no episode running.
	 */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("an entry path that stays unavailable keeps the stale-origin WARNING threshold armed")
	fun staleOriginThresholdSurvivesAnUnavailableEntryPath() {
		// Issue #1457 converted this pin: it asserted the FATAL errorStop at the 120 s bound.
		val firstRefusalAt = mutableMapOf<String, Double>()
		val heldBlock = mockk<DynamicTrackBlock>()
		val context =
			loadContext { env, inOut, real ->
				val refusingService =
					refusing(real) {
						val _ = firstRefusalAt.getOrPut(inOut.name) { Process.time() }
						ReservationResult.NonContiguousStart(inOut.name, "injected by the test")
					}
				InOutWorker(
					env,
					inOut,
					pathReservationService =
						object : PathReservationService by refusingService {
							override fun getReservedBlocks(trainId: String): List<DynamicTrackBlock> = listOf(heldBlock)

							// Available only until (and matching) the first NonContiguousStart denial: after it
							// another train occupies the entry, so the worker's own waitUntil(pathFree) can no
							// longer pass and the reservation is never re-attempted.
							override fun isPathToAnyNextSemaphoreAvailable(
								start: PathSeparator,
								next: TrackSection?
							): Boolean = inOut.name !in firstRefusalAt
						}
				)
			}

		runShuntingLoop(context, END_TIME)

		assertThat(errorStops, "the bound is a WARNING threshold, not a stop").isEmpty()
		assertWarnedOncePerRefusedInOutAtTheBound(firstRefusalAt)
	}

	/**
	 * Issue #1295 review fix (round 2): the stale holding expires mid-episode while another train keeps
	 * the entry path blocked past the episode's 120 s bound. Once the holding is gone the episode is
	 * over — what is left is ordinary contention, which must never be timed out — so the bounded poll
	 * must fall back to the plain availability wait instead of stopping the run with "stale
	 * reservation not expired". The entry route then succeeds when the path frees.
	 */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("a stale holding that expires while the entry stays blocked ends the episode, not the run")
	fun staleHoldingThatExpiresWhileTheEntryStaysBlockedEndsTheEpisode() {
		var firstRefusalAt: Double? = null
		var entryReservedAt: Double? = null
		val heldBlock = mockk<DynamicTrackBlock>()
		val context =
			loadContext { env, inOut, real ->
				InOutWorker(
					env,
					inOut,
					pathReservationService =
						object : PathReservationService by real {
							private fun holdingExpired(): Boolean =
								firstRefusalAt?.let { Process.time() >= it + HOLDING_EXPIRES_AFTER } ?: false

							override fun reservePathToAnyNextSemaphore(
								trainId: String,
								start: DynamicPathSeparator,
								next: TrackSection
							): ReservationResult {
								if (!holdingExpired()) {
									if (firstRefusalAt == null) firstRefusalAt = Process.time()
									return ReservationResult.NonContiguousStart(inOut.name, "injected by the test")
								}
								val result = real.reservePathToAnyNextSemaphore(trainId, start, next)
								if (result is ReservationResult.Success && entryReservedAt == null) {
									entryReservedAt = Process.time()
								}
								return result
							}

							override fun getReservedBlocks(trainId: String): List<DynamicTrackBlock> =
								if (firstRefusalAt == null) {
									real.getReservedBlocks(trainId)
								} else if (holdingExpired()) {
									emptyList()
								} else {
									listOf(heldBlock)
								}

							// After the first denial another train blocks the entry until well past the
							// 120 s episode bound; the stale holding expires long before that. Outside that
							// window the real availability answers, so it agrees with the real reservation
							// (a fake "free" with a real AllPathsBlocked would spin the worker in place).
							override fun isPathToAnyNextSemaphoreAvailable(
								start: PathSeparator,
								next: TrackSection?
							): Boolean {
								val blockedUntil = firstRefusalAt?.let { it + ENTRY_BLOCKED_FOR }
								return (blockedUntil == null || Process.time() >= blockedUntil) &&
									real.isPathToAnyNextSemaphoreAvailable(start, next)
							}
						}
				)
			}

		runShuntingLoop(context, END_TIME)

		assertThat(errorStops, "ordinary contention after the holding expired must not stop the run").isEmpty()
		val deniedAt = requireNotNull(firstRefusalAt) { "the stale-origin denial never happened" }
		val reservedAt = requireNotNull(entryReservedAt) { "the train never got its entry route" }
		assertThat(reservedAt - deniedAt).isGreaterThanOrEqualTo(ENTRY_BLOCKED_FOR)
		assertThat(ENTRY_BLOCKED_FOR).isGreaterThan(InOutWorker.STALE_ORIGIN_MAX_WAIT_SECONDS)
	}

	/**
	 * Issue #1295 review fix (round 3): the dispatcher replaces the stale holding with a valid entry
	 * route between two poll passes (cancel and re-grant run in one control step, so the poll never
	 * sees the briefly-empty window). The episode must then end: the train gains usable entry
	 * authority from the registry and departs on its own, so what the old deadline was still armed
	 * on is healthy operation, not the stale holding. Before the round-4 fix the bounded poll kept
	 * the deadline armed and error-stopped the run ~120 s after the first denial, possibly after the
	 * train had already left the queue.
	 */
	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("a stale holding replaced by a valid entry route mid-episode keeps the run alive")
	fun staleHoldingReplacedByAValidEntryRouteMidEpisodeKeepsTheRunAlive() {
		var deniedAt: Double? = null
		var regrantAt: Double? = null
		val heldBlock = mockk<DynamicTrackBlock>()
		val context =
			loadContext { env, inOut, real ->
				InOutWorker(
					env,
					inOut,
					pathReservationService =
						object : PathReservationService by real {
							override fun reservePathToAnyNextSemaphore(
								trainId: String,
								start: DynamicPathSeparator,
								next: TrackSection
							): ReservationResult {
								if (regrantAt == null) {
									if (deniedAt == null) deniedAt = Process.time()
									return ReservationResult.NonContiguousStart(inOut.name, "injected by the test")
								}
								return real.reservePathToAnyNextSemaphore(trainId, start, next)
							}

							// The replacement's fresh holding persists while the entry stays occupied past the
							// episode's 120 s bound (the expert scenario: a late grant or a train stranded
							// mid-leg on its own legitimately granted block — a real holding releases only as
							// the train travels or at journey end, which in vyhybna happens well inside the
							// bound). Real registry state answers everywhere else; inside the window only the
							// worker's own episode poll reads this.
							override fun getReservedBlocks(trainId: String): List<DynamicTrackBlock> {
								val findingWindow = regrantAt != null && Process.time() < requireNotNull(deniedAt) + ENTRY_BLOCKED_FOR
								return if (findingWindow) listOf(heldBlock) else real.getReservedBlocks(trainId)
							}

							// After the replacement the entry stays occupied past the episode's 120 s bound (a
							// late dispatcher grant, or a train stranded mid-leg on its own granted block);
							// outside the injected window the fake defers to the real availability — the
							// deferral rule is stated once on the sibling fake above.
							override fun isPathToAnyNextSemaphoreAvailable(
								start: PathSeparator,
								next: TrackSection?
							): Boolean {
								val entryOccupied = regrantAt != null && Process.time() < requireNotNull(deniedAt) + ENTRY_BLOCKED_FOR
								return !entryOccupied && real.isPathToAnyNextSemaphoreAvailable(start, next)
							}
						}
				)
			}

		// Issue #1627: the run's refused-entry wait events, subscribed before the run starts.
		val waitEvents = mutableListOf<RunAccountingEvent>()
		context.onRunAccountingEvent { waitEvents += it }

		val navigation = context.getRoutingServices().getTrainNavigationService()
		val reservations = context.getRoutingServices().getPathReservationService()

		var delayedTrainId: String? = null
		var entryInOut: DynamicInOut? = null
		var entryWorker: InOutWorker? = null
		var authoritySeenAt: Double? = null

		val loop =
			runShuntingLoop(context, END_TIME) { loop ->
				val wired = requireNotNull(loop.controlStepListener) { "runShuntingLoop did not install a listener" }
				loop.controlStepListener =
					ControlStepListener {
						if (delayedTrainId == null) {
							seedStaleWrongOriginRoute(loop, context, reservations)?.let { (id, entry, worker) ->
								delayedTrainId = id
								entryInOut = entry
								entryWorker = worker
							}
						}
						wired.onControlStep()
						val trainId = delayedTrainId ?: return@ControlStepListener
						val now = Process.time()
						val entry = entryInOut
						if (entry != null && authoritySeenAt == null && navigation.isPathReservedForTrain(trainId, entry)) {
							authoritySeenAt = now
						}
						if (regrantAt == null && requireNotNull(entryWorker).staleOriginDenials == 1) {
							// Production-shaped dispatcher replace: cancel the stale holding and grant a
							// valid entry route in one control step, so the bounded poll never observes
							// the briefly-empty window.
							reservations.releasePath(trainId)
							assertReservationSuccess(reservations.reservePathToAnyNextSemaphore(trainId, requireNotNull(entryInOut)))
							regrantAt = now
						}
					}
			}

		assertThat(errorStops, "a replaced stale holding must not stop the run").isEmpty()
		assertThat(delayedTrainId, "a queued train must have been seeded").isNotNull()
		val denied = requireNotNull(deniedAt) { "the stale-origin denial never happened" }
		val regranted = requireNotNull(regrantAt) { "the dispatcher replacement never happened" }
		assertThat(regranted, "the replacement follows the first denial").isGreaterThanOrEqualTo(denied)
		assertThat(requireNotNull(entryWorker).staleOriginDenials, "one denial per episode").isEqualTo(1)
		assertThat(
			requireNotNull(authoritySeenAt) { "the replacement must have granted entry authority" },
			"entry authority is seen at or after the replacement"
		).isGreaterThanOrEqualTo(regranted)
		assertThat(loop.getTrainsExited(), "the train must depart on the granted route and exit")
			.isGreaterThanOrEqualTo(1)
		// Issue #1627: the replaced holding's wait must close where the worker next sees the fresh grant
		// (one poll period past it), not as late as the plain park's wake, which the injected fake holds
		// off until ENTRY_BLOCKED_FOR past the denial.
		val waitStartedAt =
			waitEvents
				.filterIsInstance<RunAccountingEvent.RefusedEntryWaitStarted>()
				.filter { it.trainId == delayedTrainId }
				.single()
		val waitEndedAt =
			waitEvents
				.filterIsInstance<RunAccountingEvent.RefusedEntryWaitEnded>()
				.filter { it.trainId == delayedTrainId }
				.single()
		assertThat(waitStartedAt.time, "the wait opened at the first denial").isEqualTo(denied)
		assertThat(waitEndedAt.time, "the closed wait reaches at most one poll period past the grant")
			.isLessThanOrEqualTo(regranted + InOutWorker.STALE_ORIGIN_RETRY_SECONDS + 1e-6)
	}

	/**
	 * Loads `vyhybna.xml` with a process factory whose InOut workers come from [buildWorker]; every
	 * worker sees an environment that records `errorStop` into [errorStops].
	 */
	private fun loadContext(
		buildWorker: (env: SimulationEnvironment, inOut: DynamicInOut, real: PathReservationService) -> InOutWorker
	): DefaultSimulationContext {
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
								errorStops += Process.time() to error
								env.errorStop(error)
							}
						}
					return buildWorker(recording, inOut, env.getRoutingServices().getPathReservationService())
				}
			}
		return TestFixtures
			.loadShuntingSimulationContext(
				DefaultSimulationContextFactory(editingContextFactory, processFactory),
				editingContextFactory
			).tracked()
	}

	/** [real] with the entry-path setup from an InOut answered by [refusal]. */
	private fun refusing(
		real: PathReservationService,
		refusal: () -> ReservationResult
	): PathReservationService =
		object : PathReservationService by real {
			override fun reservePathToAnyNextSemaphore(
				trainId: String,
				start: DynamicPathSeparator,
				next: TrackSection
			): ReservationResult = refusal()
		}

	/**
	 * Seeds the state under test — Issue #1295's stale wrong-origin holding — for the first queued
	 * train, through the real reservation service. Bypasses the SP8 wrong-origin refusal on purpose:
	 * the stale holding is the state under test, however it came about.
	 *
	 * @return the seeded train's id, its entry InOut (the other one), and the entry InOut's worker in
	 *   [context] — or `null` when no train is queued yet, so a [ControlStepListener] can call this
	 *   until it returns non-null
	 */
	private fun seedStaleWrongOriginRoute(
		loop: ShuntingLoop,
		context: DefaultSimulationContext,
		reservations: PathReservationService
	): Triple<String, DynamicInOut, InOutWorker>? {
		val queued = loop.getQueuedTrains().firstOrNull() ?: return null
		val inOuts = context.getInOuts()
		val wrong = inOuts.single { it.name == queued.destinationInOutName }
		val entry = inOuts.single { it.name != queued.destinationInOutName }
		assertThat(wrong).isNotEqualTo(entry)
		assertReservationSuccess(reservations.reservePathToAnyNextSemaphore(queued.trainId, wrong))
		return Triple(queued.trainId, entry, context.getWorkerFor(entry))
	}

	private companion object {
		const val END_TIME = 300L

		/** Seconds after the first denial at which the injected stale holding expires. */
		const val HOLDING_EXPIRES_AFTER = 60.0

		/** Seconds after the first denial during which the entry path stays blocked (past the 120 s bound). */
		const val ENTRY_BLOCKED_FOR = 150.0
	}
}
