/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.all
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.each
import assertk.assertions.isBetween
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import assertk.assertions.single
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.DefaultPathReservationService
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.ReservationExpired
import cz.vutbr.fit.interlockSim.context.navigation.onReservationExpired
import cz.vutbr.fit.interlockSim.dispatcher.routing.toDispatchDecision
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.ExpiredRouteQuarantine
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.BlockOccupancyEventType
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchDecision
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.Dispatcher
import cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.NavigationDecoratingContext
import cz.vutbr.fit.interlockSim.testutil.ROUTE_EXTENSION_FRAGMENT
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.UncaughtSimulationExceptions
import cz.vutbr.fit.interlockSim.testutil.cellsOfType
import cz.vutbr.fit.interlockSim.util.currentSimulationTime
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The re-grant cycle of Issue #1243 on a real rule-based `ShuntingLoop` run of `vyhybna.xml`, and the
 * reference consumer [ExpiredRouteQuarantine] that ends it.
 *
 * One eastbound train is held on a platform track: a [StandingHoldScenario] picks the first eastbound
 * train whose route onto `k1` (or `k2`) has been granted while it is still on `kA`, and puts that
 * track's exit signal `doB1` (`doB2`) to STOP for good, so the train stands on the platform track alone
 * with its route beyond the signal RESERVED (traffic-simulation-expert follow-up ruling F1b). A train
 * that does not move loses its RESERVED tail every TTL (phase 2, Issue #1220); the plain
 * [RuleBasedDispatcher] grants it back in the same control step, and the cycle repeats (the control
 * arm). The quarantine forgives the first expiry and withholds every `ReservePath` for the train after
 * the second one on the same footprint, so the freed blocks go to the other trains, which run single
 * track on the other platform (the quarantine arm). A hold on `kA` would not do: `kA` is the one
 * approach every train needs (eastbound entry, westbound exit), so nothing could ever use the freed
 * tail (traffic-simulation-expert review of #1243, F1).
 *
 * ## The un-watched and the watched standstill (follow-up ruling F1c)
 *
 * The control arm's train always has a route: it stands at a STOP aspect inside a granted route, the
 * `waitUntilCrossing` standstill that the Issue #943 bound does not watch, so the plain dispatcher
 * starves the whole station silently. The quarantine withholds every route until the footprint changes,
 * a standing train cannot change its footprint without a route, and `Train.waitForPathOrReportStall`
 * watches exactly a train without a route: the quarantined train is diagnosed and the run stopped
 * [ISSUE_943_ERROR_HORIZON] seconds after its second expiry. The quarantine moves the failed train from
 * the un-watched state into the watched one, after the freed blocks went to the other trains; that
 * #943 FATAL is the quarantine arm's expected end.
 *
 * ## Measured (`vyhybna.xml`, `Random(0L)` generator, END_TIME 600 s)
 *
 * Both arms hold the first eastbound train on `k1` at `doB1`; it stands on `k1` alone at every expiry
 * and on every control step after the first. Control arm: eight expiries, at t = 130, 192, 254, 316,
 * 378, 440, 502 and 564 s (62 s apart), each `OCCUPYING_TRAIN_TAIL` freeing `doB1 -> B` (two 5 m
 * blocks and `kB`) and re-granted from `doB1` in the same control step; no errorStop, the run reaches
 * t = 600 s; one train exits, at t = 24 s, none in the remaining 576 s; no conflict. Quarantine arm: two
 * expiries (t = 130, 192 s), no route for the held train afterwards; two other trains reserve blocks of
 * the freed tail (`kB`) and two trains exit (t = 222, 252 s); the held train's #943 FATAL
 * (`no route extension at 'doB1' after 180 s of waiting`) ends the run at t = 372.7 s, the last control
 * step at t = 372 s = 192 s + 180 s; no conflict.
 *
 * The stack is the one of `RuleBasedDispatcherDeterminismRunner` (retired by #1620),
 * minus its `DispatchTickLoop`: the dispatcher decides on the simulation thread inside the control
 * step, the decisions go through a [DirectDecisionHandOff] and the [DispatchDecisionApplier], whose
 * duplicate-`ReservePath` guard is evicted on every block release exactly as
 * `ExampleRegistry.wireDispatcherAgent` evicts it. The loop runs on a [NavigationDecoratingContext] so
 * every `errorStop` (which stops the run without throwing) is recorded. Both arms run the same fixture
 * and seed; the only difference is the decorator.
 */
@Tag("integration-test")
class ExpiredRouteRegrantCycleTest : DispatcherKoinTestBase() {
	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the plain rule-based dispatcher re-grants a standing train's expired tail in the same step`() {
		val run = runStandingHold { RuleBasedDispatcher() }

		val standing = assertStandsOnPlatformAlone(run)
		assertSameStepRegrant(run, standing)
		assertStarvedWithoutDiagnosis(run, standing)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `the quarantine stops re-granting a standing train after its second expiry`() {
		val run = runStandingHold { context -> ExpiredRouteQuarantine(RuleBasedDispatcher()).alsoRegisteredOn(context) }

		val standing = assertStandsOnPlatformAlone(run)
		val quarantinedAt = assertNoRouteAfter(run, standing)
		assertFreedTailReused(run, standing, quarantinedAt)
		assertIssue943End(run, standing, quarantinedAt)
	}

	/** Register [this] quarantine for the kernel's [ReservationExpired] events before `run()`. */
	private fun ExpiredRouteQuarantine.alsoRegisteredOn(context: DefaultSimulationContext): ExpiredRouteQuarantine =
		also { context.onReservationExpired(it::onReservationExpired) }

	/**
	 * Both arms: a train was held, and it stands on the platform track alone and never passes the held
	 * signal (a 40 m train, 100 m track) -- at each expiry and on every control step after the first.
	 */
	private fun assertStandsOnPlatformAlone(run: RunRecord): Hold {
		val standing = checkNotNull(run.hold) { "no train was held on a platform track" }
		assertThat(
			run.occupiedAtEvents,
			"its occupied blocks at each expiry"
		).each { it.isEqualTo(listOf(standing.trackName)) }
		assertThat(run.occupiedAfterFirstExpiry, "its occupied blocks after the first expiry")
			.each { it.isEqualTo(listOf(standing.trackName)) }
		return standing
	}

	/** Control arm: release -> same-step re-grant -> new stall clock, again and again. */
	private fun assertSameStepRegrant(
		run: RunRecord,
		standing: Hold
	) {
		val events = run.eventsOf(standing.trainId)
		assertThat(events.size).isGreaterThanOrEqualTo(MIN_CONTROL_EXPIRIES)
		assertThat(events.map { it.kind }).each { it.isEqualTo(ReservationExpired.Kind.OCCUPYING_TRAIN_TAIL) }
		assertThat(events.map { event -> event.keptBlocks.map { it.name } })
			.each { it.isEqualTo(listOf(standing.trackName)) }
		events.zipWithNext().forEach { (earlier, later) ->
			assertThat(later.time - earlier.time, "time between expiries").isGreaterThanOrEqualTo(TTL)
		}
		// Each expiry is answered in its own control step by a ReservePath from the held signal that really
		// reserved.
		events.forEach { event ->
			assertThat(run.reservePathTimes(standing.trainId, standing.signalName), "ReservePath at ${event.time}")
				.transform { times -> times.any { it == event.time } }
				.isTrue()
			assertThat(run.reservedAt(standing.trainId), "a block reserved again at ${event.time}")
				.transform { times -> times.any { it == event.time } }
				.isTrue()
		}
	}

	/** Control arm, the harm: the run reaches its end without a diagnosis, and nothing leaves the station. */
	private fun assertStarvedWithoutDiagnosis(
		run: RunRecord,
		standing: Hold
	) {
		val firstExpiryAt = run.eventsOf(standing.trainId).first().time
		assertThat(run.errorStops, "errorStops").isEmpty()
		assertThat(run.lastControlStepAt, "last control step").isGreaterThanOrEqualTo(END_TIME - TICK)
		assertThat(run.exitTimes.filter { it > firstExpiryAt }, "exits after the first expiry").isEmpty()
		assertThat(run.conflicts).isEmpty()
		assertThat(run.uncaught).isEmpty()
	}

	/**
	 * Quarantine arm: forgiven once (re-granted), quarantined at the second expiry, so there is no third
	 * one, no ReservePath for it at all, from any origin, and no block granted to it. Returns the sim
	 * time of the quarantining expiry.
	 */
	private fun assertNoRouteAfter(
		run: RunRecord,
		standing: Hold
	): Double {
		val events = run.eventsOf(standing.trainId)
		assertThat(events.size).isEqualTo(2)
		val quarantinedAt = events[1].time
		assertThat(run.reservePathTimes(standing.trainId).filter { it >= quarantinedAt }, "ReservePaths after")
			.isEmpty()
		assertThat(run.reservedAt(standing.trainId).filter { it >= quarantinedAt }, "blocks reserved for it after")
			.isEmpty()
		assertThat(run.holdingsAfterQuarantine.filter { it != listOf(standing.trackName) }, "its holding after")
			.isEmpty()
		assertThat(run.holdingsAfterQuarantine, "control steps checked after").isNotEmpty()
		return quarantinedAt
	}

	/** Quarantine arm: the freed tail goes to another train, and traffic flows on. */
	private fun assertFreedTailReused(
		run: RunRecord,
		standing: Hold,
		quarantinedAt: Double
	) {
		val freedTail = run.eventsOf(standing.trainId)[1].releasedBlocks
		assertThat(freedTail).isNotEmpty()
		assertThat(run.otherTrainsReserving(freedTail, standing.trainId, after = quarantinedAt)).isNotEmpty()
		assertThat(run.exitTimes.filter { it > quarantinedAt }, "exits after the quarantine").isNotEmpty()
		assertThat(run.conflicts).isEmpty()
		assertThat(run.uncaught).isEmpty()
	}

	/** Quarantine arm: the #943 bound diagnoses the quarantined train, which has no route -- the expected end. */
	private fun assertIssue943End(
		run: RunRecord,
		standing: Hold,
		quarantinedAt: Double
	) {
		val diagnosis = assertThat(run.errorStops, "errorStops").single()
		diagnosis.isInstanceOf<SimulationException>()
		diagnosis.transform { it.message.orEmpty() }.all {
			startsWith("${standing.trainId}: $ROUTE_EXTENSION_FRAGMENT at")
			contains("after 180 s of waiting")
		}
		assertThat(run.lastControlStepAt, "last control step")
			.isBetween(
				quarantinedAt + ISSUE_943_ERROR_HORIZON - TICK,
				quarantinedAt + ISSUE_943_ERROR_HORIZON + TICK
			)
	}

	/** The train the scenario holds, the platform track it stands on and the exit signal it is held at. */
	private class Hold(
		val trainId: String,
		val trackName: String,
		val signalName: String
	)

	/** What one run recorded; every list was written on the simulation thread. */
	private class RunRecord {
		var hold: Hold? = null
		val events = mutableListOf<ReservationExpired>()
		val appliedReservePaths = mutableListOf<Pair<Double, DispatchDecision.ReservePath>>()
		val reservations = mutableListOf<Reservation>()
		val holdingsAfterQuarantine = mutableListOf<List<String?>>()
		val occupiedAtEvents = mutableListOf<List<String?>>()
		val occupiedAfterFirstExpiry = mutableListOf<List<String?>>()
		val exitTimes = mutableListOf<Double>()
		val conflicts = mutableListOf<Any>()
		val errorStops = mutableListOf<Throwable>()
		var uncaught: List<Throwable> = emptyList()
		var lastControlStepAt = Double.NaN

		fun eventsOf(trainId: String): List<ReservationExpired> = events.filter { it.trainId == trainId }

		/** Sim times at which a `ReservePath` of [trainId] was applied, from [fromSemaphoreName] or any origin. */
		fun reservePathTimes(
			trainId: String,
			fromSemaphoreName: String? = null
		): List<Double> =
			appliedReservePaths
				.filter { (_, decision) ->
					decision.trainId == trainId &&
						(fromSemaphoreName == null || decision.fromSemaphoreName == fromSemaphoreName)
				}.map { it.first }

		/** Sim times at which a block was reserved for [trainId]. */
		fun reservedAt(trainId: String): List<Double> = reservations.filter { it.trainId == trainId }.map { it.time }

		/** The trains other than [trainId] that reserved one of [blocks] strictly after [after]. */
		fun otherTrainsReserving(
			blocks: List<DynamicTrackBlock>,
			trainId: String,
			after: Double
		): Set<String> =
			reservations
				.filter { it.time > after && it.trainId != trainId && it.block in blocks }
				.mapTo(HashSet()) { it.trainId }
	}

	private class Reservation(
		val time: Double,
		val trainId: String,
		val block: DynamicTrackBlock
	)

	/** The simulation stack one run drives: the fixture context, its loop and the services the test reads. */
	private class Stack(
		val context: DefaultSimulationContext,
		val loop: ShuntingLoop,
		val service: DefaultPathReservationService,
		val registry: PathReservationRegistry,
		val exitSignals: Map<String, DynamicRailSemaphore>
	) {
		/** Carries the dispatcher's decisions from the control step to the [DispatchDecisionApplier]. */
		val queue = DirectDecisionHandOff()
	}

	/**
	 * Run [END_TIME] simulated seconds of the stack with the dispatcher [makeDispatcher] builds, the
	 * [StandingHoldScenario] observing every control step.
	 */
	private fun runStandingHold(makeDispatcher: (DefaultSimulationContext) -> Dispatcher): RunRecord {
		val record = RunRecord()
		val stack = newStack(record)
		val dispatcher = makeDispatcher(stack.context)
		val scenario = StandingHoldScenario(stack.loop, stack.registry, stack.exitSignals)
		recordExpiries(stack, scenario, record)
		val applier = newApplier(stack, record)
		recordBlockEvents(stack.service, applier, record)
		recordConflicts(stack.context, record)
		installControlStep(stack, dispatcher, scenario, applier, record)
		stack.context.setMainProcess(stack.loop)
		// Since Issue #1112 a process failure ends the run and propagates from run() as a ProcessFailedException;
		// the recorder keeps catching whatever still reaches the uncaught-exception handler.
		record.uncaught = UncaughtSimulationExceptions.record { stack.context.run() }.uncaught
		record.hold = scenario.hold
		return record
	}

	/** The `vyhybna.xml` fixture, a [ShuntingLoop] over it, and the services this test reads. */
	private fun newStack(record: RunRecord): Stack {
		val context = TestFixtures.newShuntingSimulationContext().tracked()
		// Creates the dynamic InOut wrappers ShuntingLoop's constructor needs; the list itself is not used.
		context.getInOuts()
		// The real navigation: the wrapper only reports every errorStop to this test.
		val env =
			NavigationDecoratingContext(context, context.getRoutingServices().getTrainNavigationService()) {
				record.errorStops += it
			}
		val semaphores = context.cellsOfType<DynamicRailSemaphore>().associateBy { it.name }
		return Stack(
			context = context,
			loop = ShuntingLoop(env, END_TIME),
			service = context.getRoutingServices().getPathReservationService() as DefaultPathReservationService,
			registry = context.scope.get<PathReservationRegistry>(),
			exitSignals = PLATFORM_EXITS.mapValues { (_, signal) -> checkNotNull(semaphores[signal]) { signal } }
		)
	}

	/** Record every [ReservationExpired], and the held train's occupied blocks at each of its own. */
	private fun recordExpiries(
		stack: Stack,
		scenario: StandingHoldScenario,
		record: RunRecord
	) {
		// Records only: the registry read is a query, never a call back into a mutating seam.
		stack.context.onReservationExpired { event ->
			record.events += event
			if (event.trainId == scenario.hold?.trainId) {
				record.occupiedAtEvents += stack.registry.getOccupiedBlocks(event.trainId).map { it.name }
			}
		}
	}

	/** The applier of the dispatcher's decisions over the real actuator, recording each applied `ReservePath`. */
	private fun newApplier(
		stack: Stack,
		record: RunRecord
	): DispatchDecisionApplier =
		DispatchDecisionApplier(
			queue = stack.queue,
			networkActuator = DefaultNetworkActuatorPort(env = stack.context),
			onApproveTrain = stack.loop::approveQueuedTrain,
			onBlockTransition = stack.loop::incrementBlockTransition,
			onFailedReservation = stack.loop::incrementFailedReservation,
			onDecisionApplied = { decision ->
				if (decision is DispatchDecision.ReservePath) {
					record.appliedReservePaths += currentSimulationTime() to decision
				}
			},
			routeTable = RouteTable.EMPTY
		)

	/** Record every block reservation, and evict the applier's duplicate guard on every release. */
	private fun recordBlockEvents(
		service: DefaultPathReservationService,
		applier: DispatchDecisionApplier,
		record: RunRecord
	) {
		service.addBlockOccupancyListener { event ->
			when (event.type) {
				// The duplicate-ReservePath guard, evicted as ExampleRegistry.wireDispatcherAgent evicts it.
				BlockOccupancyEventType.BLOCK_RELEASED -> event.trainId?.let(applier::evictReservationsFor)
				BlockOccupancyEventType.BLOCK_RESERVED ->
					event.trainId?.let { record.reservations += Reservation(currentSimulationTime(), it, event.block) }
				else -> Unit
			}
		}
	}

	/** Record every detected conflict and collision warning. */
	private fun recordConflicts(
		context: DefaultSimulationContext,
		record: RunRecord
	) {
		context.onConflictDetectedEvent { record.conflicts += it }
		context.getCollisionServices().onCollisionWarning { record.conflicts += it }
	}

	/**
	 * Each control step: record the exits, let [scenario] hold its train, run [dispatcher] on the step's
	 * observation through the queue and [applier], hold again, and record the held train's blocks.
	 */
	private fun installControlStep(
		stack: Stack,
		dispatcher: Dispatcher,
		scenario: StandingHoldScenario,
		applier: DispatchDecisionApplier,
		record: RunRecord
	) {
		val loop = stack.loop
		val perceptionPort = DefaultNetworkPerceptionPort(env = stack.context, activeTrains = loop::getApprovedTrains)
		loop.snapshotCaptureHook = perceptionPort::captureSnapshot
		loop.controlStepListener =
			ControlStepListener {
				record.lastControlStepAt = currentSimulationTime()
				repeat(loop.getTrainsExited() - record.exitTimes.size) { record.exitTimes += record.lastControlStepAt }
				scenario.observe()
				val observation =
					DispatchObservation(
						perceptionPort.snapshot(),
						loop.getQueuedTrains(),
						loop.getInnerBlockInputs(),
						loop.getOuterBlockInputs()
					)
				stack.queue.postAll(
					dispatcher.decide(observation).mapNotNull { it.toDispatchDecision() },
					ActionAuthor.RULE_BASED
				)
				applier.onControlStep()
				scenario.holdAfterTheDispatcher()
				recordHeldTrain(scenario.hold, stack.registry, record)
			}
	}

	/** After one expiry of [held], its occupied blocks; after its second, its whole holding. */
	private fun recordHeldTrain(
		held: Hold?,
		registry: PathReservationRegistry,
		record: RunRecord
	) {
		if (held == null) return
		val heldEvents = record.eventsOf(held.trainId).size
		if (heldEvents >= 1) {
			record.occupiedAfterFirstExpiry.add(registry.getOccupiedBlocks(held.trainId).map { it.name })
		}
		if (heldEvents >= 2) record.holdingsAfterQuarantine.add(registry.getBlocks(held.trainId).map { it.name })
	}

	/**
	 * A standing hold on a platform track (traffic-simulation-expert follow-up ruling F1b on #1243), after
	 * `ReservationTailExpiryScenarioTest.StopOnceScenario` (`:core` jvmTest), but not one-off. The first
	 * approved train that still stands on `kA` alone (eastbound, before `zA`) and whose route onto a
	 * platform track has been granted (its holding contains `k1` or `k2`) is held: the exit signal of that
	 * track ([PLATFORM_EXITS]: `doB1` for `k1`, `doB2` for `k2`) is put to STOP at once, so the train passes
	 * `zA`, brakes towards the exit signal and stands on the platform track alone (a 40 m train on a
	 * 100 m track). From then on the signal is put back to STOP on every control step while the train is
	 * approved -- at the start of the step and again after the dispatcher's decisions were applied, so a
	 * re-grant never shows the train a proceed aspect. No other train can be routed through that signal:
	 * the track is the held train's. The hold is the scenario's stand-in for a train that cannot move;
	 * whether its route comes back is the dispatcher's business. All of it runs on the simulation thread.
	 */
	private class StandingHoldScenario(
		private val loop: ShuntingLoop,
		private val registry: PathReservationRegistry,
		private val exitSignals: Map<String, DynamicRailSemaphore>
	) {
		var hold: Hold? = null
			private set
		private var heldSignal: DynamicRailSemaphore? = null

		/** At the start of a control step, after the kernel's expiry tick and before the dispatcher. */
		fun observe() {
			if (hold == null) holdTheFirstEastboundTrain() else holdAfterTheDispatcher()
		}

		/** Put the held signal back to STOP while the held train is approved. */
		fun holdAfterTheDispatcher() {
			val held = hold ?: return
			if (loop.getApprovedTrains().any { it.name == held.trainId }) checkNotNull(heldSignal).signal = Signal.STOP
		}

		private fun holdTheFirstEastboundTrain() {
			for (train in loop.getApprovedTrains()) {
				if (registry.getOccupiedBlocks(train.name).map { it.name } != listOf("kA")) continue
				// Its route onto a platform track has landed: the holding contains k1 or k2.
				val track =
					registry
						.getBlocks(train.name)
						.firstNotNullOfOrNull { block -> block.name?.takeIf { it in exitSignals } }
						?: continue
				val exit = checkNotNull(exitSignals[track])
				exit.signal = Signal.STOP
				heldSignal = exit
				hold = Hold(train.name, track, exit.name)
				return
			}
		}
	}

	private companion object {
		const val END_TIME: Long = 600L
		const val TTL = DefaultPathReservationService.DEFAULT_RESERVATION_TTL_SIM_SECONDS

		/** The loop's control period: `ShuntingLoop.iteration()` runs every 2.0 simulated seconds. */
		const val TICK = 2.0

		/** Expiries of the standing train the plain dispatcher must show inside [END_TIME] (eight measured). */
		const val MIN_CONTROL_EXPIRIES = 3

		/**
		 * The Issue #943 awaiting-extension error horizon, in simulated seconds: `Train`'s
		 * `OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS` (`internal` to `:core`, so it cannot be referenced
		 * here), pinned in `:core` by `Issue943OwnershipConflictStallBoundTest`. A drift of that horizon
		 * fails this test on purpose: the quarantine arm's end is timed by it.
		 */
		const val ISSUE_943_ERROR_HORIZON = 180.0

		/** The platform tracks of `vyhybna.xml` and their eastbound exit signals. */
		val PLATFORM_EXITS = mapOf("k1" to "doB1", "k2" to "doB2")
	}
}
