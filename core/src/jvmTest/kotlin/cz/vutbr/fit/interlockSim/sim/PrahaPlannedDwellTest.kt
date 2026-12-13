/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.2 (Issue #1590): the planned dwell and the planned station track of the Praha peak timetable.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isTrue
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.onReservationExpired
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.util.cellsOfType
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.test.get
import org.slf4j.LoggerFactory

/**
 * The planned stop of Issue #1590 (traffic-simulation-expert ruling, decisions 4, 6 and 7) on the no-disturbance
 * Praha peak run with the synchronous rule-based dispatcher (the control arm's policy, [ReservationTargetPolicy]):
 *
 * - no train starts from its station track before max(planned departure, stand + minimum dwell), even when its
 *   departure signal is forced to a proceed aspect during the dwell;
 * - at the ready second the flag clears, the departure route is set at a control step at or after it, and the stall
 *   wait counts from the ready second (no stall WARN, no `ReservationExpired`);
 * - every train lists its planned and its used station track.
 *
 * A sampler reads the trains at every control step; it forces the proceed aspect for one control step on one dwell.
 */
@Tag("integration-test")
class PrahaPlannedDwellTest : KoinTestBase() {
	private companion object {
		const val END_TIME: Long = 5400L

		/** The control step of [ShuntingLoop]: two simulated seconds. */
		const val CONTROL_STEP_SECONDS: Double = 2.0
	}

	/** What the sampler saw. */
	private class Witness {
		val earlyStarts = mutableListOf<String>()
		val stands = mutableMapOf<String, Double>()
		val readies = mutableMapOf<String, Double>()
		val departures = mutableMapOf<String, Double>()
		var forcedAspectTrain: String? = null
		var forcedAspectHeld = true
		var lastSeen = 0.0
		var commandedDwellRefused = false
		val flagAfterReady = mutableListOf<String>()

		/** The dwell inputs seen, the dwell inputs whose own exit was listed but held, and waits read in a dwell. */
		var dwellInputs = 0
		var dwellExitWaitPreconditions = 0
		val dwellWaits = mutableListOf<String>()
	}

	private fun prahaContext(): DefaultSimulationContext {
		val ctx: DefaultSimulationContext =
			CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts()
		return ctx
	}

	@Test
	fun `the no-disturbance peak keeps every planned dwell and ends naturally`() {
		val ctx = prahaContext()
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				plannedArrivals = PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains, ArrivalDisturbance.None) }
			)
		wireSynchronousDispatcher(ctx, loop)
		ctx.setMainProcess(loop)
		val expired = mutableListOf<String>()
		ctx.onReservationExpired { expired += "${it.trainId} at ${it.time}" }
		val stands = mutableListOf<TrainJourneyEvent.StoodOnStationTrack>()
		ctx.onTrainJourneyEvent { if (it is TrainJourneyEvent.StoodOnStationTrack) stands += it }
		val witness = Witness()
		val signals = ctx.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>()
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		val sampler = Sampler(loop, witness, signals)
		loop.controlStepListener =
			ControlStepListener {
				sampler.sample(Process.time())
				dispatcherStep.onControlStep()
			}

		val warns = captureStallWarns { ctx.run() }
		println(
			"#1590 peak no-disturbance: stall WARNs $warns; deviations ${stands.count { it.usedTrack != it.plannedTrack }}"
		)
		println(
			"#1590 dwell wait witness: ${witness.dwellInputs} dwell-input observations, " +
				"${witness.dwellExitWaitPreconditions} with the own exit listed but held, " +
				"waits measured during a dwell ${witness.dwellWaits}"
		)

		assertThat(witness.lastSeen, name = "last sampled second").isGreaterThanOrEqualTo(END_TIME - 1.0)
		assertThat(loop.getTrainsExited(), name = "trains exited").isEqualTo(PrahaPeakTimetable.trains.size)
		assertThat(witness.earlyStarts, name = "trains that moved before their ready second").isEmpty()
		assertThat(witness.forcedAspectHeld, name = "train ${witness.forcedAspectTrain} stayed under a proceed aspect")
			.isTrue()
		assertThat(witness.commandedDwellRefused, name = "holdAtStation refused during a planned dwell").isTrue()
		assertThat(witness.flagAfterReady, name = "dwell flag still set at or after the ready second").isEmpty()
		// Issue #1590 (Copilot review round): a planned dwell is not a wait — the own-exit wait clock starts at
		// the ready second, so no dwelling train's input ever reads a destinationWaitSeconds.
		assertThat(witness.dwellWaits, name = "waits measured during a planned dwell").isEmpty()
		assertThat(stands.count { it.usedTrack != it.plannedTrack }, name = "station-track deviations").isEqualTo(0)
		assertThat(expired, name = "ReservationExpired events").isEmpty()
		// A stall WARN is allowed only for a wait that began at or after the train's ready second: such a wait is a
		// conflict between departures (two trains of the timetable leave by one exit at one second), not a dwell.
		val dwellWarns =
			warns.filterNot { warn ->
				val train = witness.readies.keys.firstOrNull { warn.message.startsWith("$it:") }
				train != null && warn.second >= witness.readies.getValue(train) + Train.OWNERSHIP_CONFLICT_WARN_HORIZON_SECONDS
			}
		assertThat(dwellWarns, name = "stall WARNs caused by a dwell").isEmpty()
		assertThat(stands.map { it.number }.sorted(), name = "trains that stood").isEqualTo((1..24).toList())
		for (train in witness.departures.keys) {
			val ready = witness.readies.getValue(train)
			assertThat(witness.departures.getValue(train), name = "$train departure").isGreaterThanOrEqualTo(ready)
		}
		val byTrain = PrahaPeakTimetable.trains.associateBy { it.number }
		for (stand in stands) {
			val planned = byTrain.getValue(stand.number)
			assertThat(stand.plannedTrack, name = "planned track of train ${stand.number}").isEqualTo(planned.plannedTrack)
			val ready = maxOf(planned.departureSecond, stand.time + planned.minimumDwellSeconds)
			assertThat(witness.readies.getValue(stand.trainId), name = "ready second of ${stand.trainId}").isEqualTo(ready)
		}
	}

	/** The journey events of one control run of the peak under [disturbance], without the run-local train names. */
	private fun journeyEvents(disturbance: ArrivalDisturbance): List<String> {
		val ctx = prahaContext()
		val loop =
			ShuntingLoop(
				ctx,
				END_TIME,
				plannedArrivals = PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains, disturbance) }
			)
		wireSynchronousDispatcher(ctx, loop)
		ctx.setMainProcess(loop)
		val names = mutableMapOf<String, Int>()
		val events = mutableListOf<String>()
		ctx.onTrainJourneyEvent { event ->
			val ordinal = names.getOrPut(event.trainId) { names.size + 1 }
			events += "$ordinal ${event::class.simpleName} ${event.time} ${event.toString().substringAfter(event.trainId)}"
		}
		ctx.run()
		return events
	}

	@Test
	fun `two control runs of one seed give equal event lists`() {
		val first = journeyEvents(ArrivalDisturbance.Normal(3L))

		assertThat(journeyEvents(ArrivalDisturbance.Normal(3L)), name = "second run of seed 3").isEqualTo(first)
	}

	/** One stall WARN of [Train] with the simulated second it was written at. */
	private data class StallWarn(
		val second: Double,
		val message: String
	)

	/** Runs [block] and returns the stall WARNs of [Train] it wrote, stamped with the simulated second. */
	private fun captureStallWarns(block: () -> Unit): List<StallWarn> {
		val logger = LoggerFactory.getLogger(Train::class.java) as Logger
		val warns = mutableListOf<StallWarn>()
		val appender =
			object : AppenderBase<ILoggingEvent>() {
				override fun append(event: ILoggingEvent) {
					if ("still waiting" in event.formattedMessage) warns += StallWarn(Process.time(), event.formattedMessage)
				}
			}.also { it.start() }
		logger.addAppender(appender)
		try {
			block()
		} finally {
			logger.detachAppender(appender)
		}
		return warns
	}

	/**
	 * Reads the loop's trains at every control step: a train that stood must not move before its ready second; on
	 * the first long dwell it forces the departure signal to a proceed aspect for one control step and checks the
	 * train stays.
	 */
	private class Sampler(
		private val loop: ShuntingLoop,
		private val witness: Witness,
		private val signals: List<DynamicRailSemaphore>
	) {
		private var forced: DynamicRailSemaphore? = null
		private var forcedUntil = 0.0

		fun sample(now: Double) {
			witness.lastSeen = now
			forced?.takeIf { now >= forcedUntil }?.let {
				it.signal = Signal.STOP
				forced = null
			}
			scanDwellWaits(witness, now)
			for (train in loop.getApprovedTrains()) observe(train, now)
		}

		/**
		 * Issue #1590 (Copilot review round): a dwelling train's own-exit wait must not be measured — the clock
		 * starts at the ready second, so no input whose owner awaits its planned departure ever reads a
		 * [BlockInputObservation.destinationWaitSeconds]. The precondition count says how many of those inputs
		 * had their exit listed but held (the shape that reads a wait on an unfixed shell).
		 */
		private fun scanDwellWaits(
			witness: Witness,
			now: Double
		) {
			for (input in loop.getInnerBlockInputs() + loop.getOuterBlockInputs()) {
				if (!input.ownerAwaitsPlannedDeparture) continue
				witness.dwellInputs++
				// The gate's exact precondition (ReservationTargetPolicy.isWaitingForOwnExit), not a hand-rolled twin.
				if (!ReservationTargetPolicy.isWaitingForOwnExit(input.candidateTargets, input.destinationName)) continue
				witness.dwellExitWaitPreconditions++
				if (input.destinationWaitSeconds != null) {
					witness.dwellWaits +=
						"${input.ownerTrainId} at $now s waits ${input.destinationWaitSeconds} s here for ${input.destinationName}"
				}
			}
		}

		private fun observe(
			train: Train,
			now: Double
		) {
			val ready = train.plannedReadySecond ?: return
			witness.readies[train.name] = ready
			if (train.name !in witness.stands) witness.stands[train.name] = now
			val moving = train.getVelocity() > 0.0
			if (moving && now < ready) witness.earlyStarts += "${train.name} at $now (ready $ready)"
			if (now >= ready && train.isStationDwelling) witness.flagAfterReady += "${train.name} at $now (ready $ready)"
			if (moving && train.name !in witness.departures) witness.departures[train.name] = now
			if (witness.forcedAspectTrain == train.name && forced != null && moving) witness.forcedAspectHeld = false
			if (witness.forcedAspectTrain == null && train.isStationDwelling && now + 2 * CONTROL_STEP_SECONDS < ready) {
				val departure = signals.firstOrNull { it === train.nextSemaphore() } ?: return
				departure.signal = Signal.S30
				forced = departure
				forcedUntil = now + CONTROL_STEP_SECONDS
				witness.forcedAspectTrain = train.name
				// The commanded dwell and the planned dwell exclude each other through the flag's guard.
				witness.commandedDwellRefused = runCatching { train.holdAtStation(10.0) }.isFailure
			}
		}
	}
}
