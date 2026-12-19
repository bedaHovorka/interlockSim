/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.3 (Issue #1591): the test-side probe of a Praha peak control-arm run.
 */
package cz.vutbr.fit.interlockSim

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.ports.TrainMotionState
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.util.currentSimulationTimeOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The test-side probe of one Praha peak control-arm run (Issue #1591; open point "where the per-tick count is
 * read": a test-side count, no run-JSON key). It reads three things, none of which changes the run:
 *
 * - every call of the rule-based planner ([ProbingPlanner]): the decisions it returns per control tick and the
 *   observation it read (which trains stand, where, whether in a station dwell; the own-exit waits);
 * - every control step on the simulation thread ([attach]): whether some train has actionable work, read after the
 *   wired control step ([ShuntingLoop.hasActionableWork], the predicate of the idle-work trigger, in its order);
 * - the WARN and ERROR lines of the simulation package ([StallLogCapture]): the 60 s stall WARNs and the
 *   180 s error stops of `Train.waitForPathOrReportStall`, each with the simulated second it was logged at.
 *
 * The rule-based arm sends no hold (R44), so no wait of a control run is a held wait.
 */
internal class PrahaPeakControlRunProbe {
	/** One planner call: its simulated second and the non-`NoAction` decisions it returned, by type. */
	data class PlanTick(
		val simTime: Double,
		val decisionTypes: List<String>
	) {
		val decisions: Int get() = decisionTypes.size
	}

	/** Where a train stands at one planner call, and why. */
	data class StandSample(
		val simTime: Double,
		val trainId: String,
		val location: String,
		val state: WaitState,
		/** The candidate targets of the input the train faces, `name(free|busy)`; empty when none were resolved. */
		val candidates: String = ""
	)

	/**
	 * The state of a standing train (the rule-based arm holds no train, so [HELD] never shows). [DWELLING] asks the
	 * snapshot's sampled motion state ([TrainMotionState.STATION_DWELL], Issue #1472), so a train stopped on its
	 * approach stays [NEITHER] and its wait stays in the ready-train summaries.
	 */
	enum class WaitState(
		val label: String
	) {
		HELD("held"),
		DWELLING("dwelling"),
		NEITHER("neither"),
		QUEUED("queued, not admitted")
	}

	/** One control step: its simulated second and whether some train had actionable work, read after the wired step ran. */
	data class StepSample(
		val simTime: Double,
		val actionable: Boolean
	)

	/** One own-exit wait reading (`BlockInputObservation.destinationWaitSeconds`). */
	data class OwnExitWait(
		val simTime: Double,
		val trainId: String,
		val signal: String,
		val destination: String,
		val waitSeconds: Double,
		/**
		 * Whether the owner still awaited its planned departure (it stood in its planned dwell). Structurally
		 * always `false`: per the Issue #1590 rule the shell measures no own-exit wait at all while the flag
		 * holds, so a row exists only when the owner is ready — see [longestReadyOwnExitWait]. Kept until the
		 * open own-exit ruling decides the report shape.
		 */
		val ownerDwelling: Boolean
	)

	/** One WARN or ERROR line of the simulation package, with the simulated second it was logged at. */
	data class LoggedLine(
		val simTime: Double?,
		val level: String,
		val message: String
	)

	val planTicks: MutableList<PlanTick> = CopyOnWriteArrayList()
	val standSamples: MutableList<StandSample> = CopyOnWriteArrayList()

	/** One sample per control step; O(1) appends, one per step of every run ([ConcurrentLinkedQueue]). */
	val stepSamples: MutableCollection<StepSample> = ConcurrentLinkedQueue()
	val ownExitWaits: MutableList<OwnExitWait> = CopyOnWriteArrayList()
	val loggedLines: MutableList<LoggedLine> = CopyOnWriteArrayList()

	/** The entry and the timetabled exit InOut of each train seen in the queue. */
	val journeys: MutableMap<String, Pair<String, String>> = java.util.concurrent.ConcurrentHashMap()

	/** Records one planner call: the observation [observation] and the [decisions] the planner returned. */
	fun onPlan(
		observation: DispatchObservation,
		decisions: List<HighLevelCommand>
	) {
		val time = observation.snapshot.simTime
		planTicks +=
			PlanTick(time, decisions.filterNot { it is HighLevelCommand.NoOp }.map { it::class.simpleName ?: "?" })
		val inputs = observation.innerBlockInputs + observation.outerBlockInputs
		// The rule-based arm's observation carries train positions, not perceptions: the signal a standing train
		// faces is the input it approaches.
		for (position in observation.snapshot.trainPositions) {
			if (position.velocity != 0.0) continue
			val facing =
				inputs.firstOrNull { it.ownerTrainId == position.trainId && it.isApproachingThisInput }
			val location =
				when {
					position.frontSectionName == null -> "entry InOut (not entered)"
					facing != null -> facing.towardSemaphoreName
					else -> "section ${position.frontSectionName}"
				}
			// The sample's motion state is the actual dwell; see [WaitState] (the awaiting flag stays read only
			// for the own-exit waits below).
			val state =
				if (position.state == TrainMotionState.STATION_DWELL) WaitState.DWELLING else WaitState.NEITHER
			val candidates =
				facing?.candidateTargets.orEmpty().joinToString(" ") { "${it.name}(${if (it.available) "free" else "busy"})" }
			standSamples += StandSample(time, position.trainId, location, state, candidates)
		}
		for (queued in observation.unapprovedTrains) {
			journeys.putIfAbsent(queued.trainId, queued.entryInOutName to queued.destinationInOutName)
			standSamples += StandSample(time, queued.trainId, "queue at ${queued.entryInOutName}", WaitState.QUEUED)
		}
		for (input in inputs) {
			val wait = input.destinationWaitSeconds ?: continue
			val owner = input.ownerTrainId ?: continue
			ownExitWaits +=
				OwnExitWait(
					time,
					owner,
					input.towardSemaphoreName,
					input.destinationName ?: "?",
					wait,
					input.ownerAwaitsPlannedDeparture
				)
		}
	}

	/**
	 * Wraps the control-step listener the wiring set on [loop] in a [PostStepWorkRecorder] — its class KDoc keeps
	 * the order contract. Call after the example is built and before it runs.
	 */
	fun attach(loop: ShuntingLoop) {
		val wired = checkNotNull(loop.controlStepListener) { "the example wired no control-step listener" }
		val sink = stepSamples
		loop.controlStepListener =
			PostStepWorkRecorder(wired, { loop.hasActionableWork() }) { sink += it }
	}

	/** A planner that returns what the delegated planner returns and records each call in [probe]. */
	class ProbingPlanner(
		private val delegate: DispatcherPlanner,
		private val probe: () -> PrahaPeakControlRunProbe?
	) : DispatcherPlanner by delegate {
		override suspend fun plan(observation: DispatchObservation): List<HighLevelCommand> {
			val decisions = delegate.plan(observation)
			probe()?.onPlan(observation, decisions)
			return decisions
		}
	}

	/**
	 * Wraps a [delegate] control step and records the actionable work ([actionableWork]) it leaves, once the
	 * delegate ran — the order the idle-work trigger reads the predicate in (`IdleWorkWatchdogStep` wraps its
	 * listener the same way). A read before the step could replay an actionable state the step already resolved,
	 * for example the approval that drained the queue. The recording goes to [record] with the simulated second
	 * (`NaN` when the call runs outside a simulation, the unit-test path).
	 */
	class PostStepWorkRecorder(
		private val delegate: ControlStepListener,
		private val actionableWork: () -> Boolean,
		private val record: (StepSample) -> Unit
	) : ControlStepListener {
		override fun onControlStep() {
			delegate.onControlStep()
			record(StepSample(currentSimulationTimeOrNull() ?: Double.NaN, actionableWork()))
		}
	}

	/** Keeps the WARN and ERROR lines of the simulation package in [probe], with the simulated second. */
	class StallLogCapture(
		private val probe: PrahaPeakControlRunProbe
	) : AppenderBase<ILoggingEvent>() {
		private val logger = LoggerFactory.getLogger(SIM_PACKAGE) as Logger

		/** `Train`'s logger, raised to INFO during the capture for its one deferral line per wait (Issue #1675). */
		private val trainLogger = LoggerFactory.getLogger(TRAIN_LOGGER) as Logger
		private var trainLevel: Level? = null

		override fun append(event: ILoggingEvent) {
			val deferral = event.level == Level.INFO && STALL_DEFERRAL in event.formattedMessage
			if (!deferral && !event.level.isGreaterOrEqual(Level.WARN)) return
			probe.loggedLines += LoggedLine(currentSimulationTimeOrNull(), event.level.toString(), event.formattedMessage)
		}

		/** Starts the capture. */
		fun install() {
			start()
			trainLevel = trainLogger.level
			trainLogger.level = Level.INFO
			logger.addAppender(this)
		}

		/** Stops the capture. */
		fun uninstall() {
			logger.detachAppender(this)
			trainLogger.level = trainLevel
			stop()
		}
	}

	// ---- analysis -------------------------------------------------------------------------------------------

	/** One continuous stand of a train at one place in one state, at control-tick resolution. */
	data class Wait(
		val trainId: String,
		val location: String,
		val state: WaitState,
		val start: Double,
		val end: Double,
		val openAtRunEnd: Boolean,
		/** The candidate targets seen at the last tick of the stand. */
		val lastCandidates: String = ""
	) {
		val length: Double get() = end - start
	}

	/**
	 * The stands of every train, built from [standSamples] at control-tick resolution: a stand starts at the
	 * first planner call that sees the train stand at a place in a state and ends at the first call that does
	 * not (so a length can be up to one control step longer than the true wait).
	 */
	fun waits(): List<Wait> {
		val tickTimes = planTicks.map { it.simTime }.distinct().sorted()
		val lastTick = tickTimes.lastOrNull() ?: return emptyList()
		val byTick = standSamples.groupBy { it.simTime }
		val open = mutableMapOf<String, StandSample>()
		val last = mutableMapOf<String, StandSample>()
		val done = mutableListOf<Wait>()
		for (time in tickTimes) {
			val now = byTick[time].orEmpty().associateBy { it.trainId }
			for ((train, since) in open.entries.toList()) {
				val sample = now[train]
				if (sample == null || sample.location != since.location || sample.state != since.state) {
					val seen = last.getValue(train).candidates
					done += Wait(train, since.location, since.state, since.simTime, time, openAtRunEnd = false, seen)
					open.remove(train)
				}
			}
			for ((train, sample) in now) {
				open.putIfAbsent(train, sample)
				last[train] = sample
			}
		}
		open.values.forEach {
			val seen = last.getValue(it.trainId).candidates
			done += Wait(it.trainId, it.location, it.state, it.simTime, lastTick, openAtRunEnd = true, seen)
		}
		return done.sortedBy { it.start }
	}

	/** The 60 s stall WARNs of `Train.waitForPathOrReportStall`. */
	fun stallWarns(): List<LoggedLine> = loggedLines.filter { it.level == "WARN" && STALL_WARN in it.message }

	/** The 180 s error stops of `Train.waitForPathOrReportStall`. */
	fun stallErrorStops(): List<LoggedLine> = loggedLines.filter { line -> STALL_STOPS.any { it in line.message } }

	/** The deferrals of the 180 s stop (Issue #1675): one INFO line per deferred wait, naming its backing train. */
	fun stallDeferrals(): List<LoggedLine> = loggedLines.filter { it.level == "INFO" && STALL_DEFERRAL in it.message }

	/** The error stops at the hard bound of a deferred wait (Issue #1675). */
	fun boundStops(): List<LoggedLine> = stallErrorStops().filter { STALL_BOUND in it.message }

	/** The decisions per planner call, all calls. */
	fun decisionsPerTick(): List<Int> = planTicks.map { it.decisions }

	/** The decisions per simulated minute (minute `m` covers `[60 m, 60 m + 60)`), every minute of the run. */
	fun decisionsPerMinute(): List<Int> {
		val last = planTicks.maxOfOrNull { it.simTime } ?: return emptyList()
		val perMinute = IntArray((last / SECONDS_PER_MINUTE).toInt() + 1)
		planTicks.forEach { perMinute[(it.simTime / SECONDS_PER_MINUTE).toInt()] += it.decisions }
		return perMinute.toList()
	}

	/**
	 * The idle clock of the watchdog's idle-work trigger (ruling R2) replayed over this run, as the LLM arm would
	 * see it if the rule-based arm's decisions were its commands: every planner call with a decision counts as a
	 * command carried out (an upper bound on activity: the run JSON's refusal counts say how close), every step's
	 * [StepSample.actionable] is the trigger's predicate. Returns the longest idle time seen and the steps at which
	 * the trigger would fire for [bound].
	 */
	fun idleReplay(bound: Double): IdleReplay {
		val watchdog = IdleWorkWatchdog(bound)
		val commands = planTicks.filter { it.decisions > 0 }.map { it.simTime }.sorted()
		var next = 0
		var workSince: Double? = null
		var lastCommand: Double? = null
		var longest = 0.0
		var longestAt = 0.0
		var firedAt: Double? = null
		for (step in stepSamples.sortedBy { it.simTime }) {
			while (next < commands.size && commands[next] <= step.simTime) {
				lastCommand = commands[next]
				watchdog.noteCommandCarriedOut(commands[next])
				next++
			}
			if (watchdog.atControlStep(step.simTime, step.actionable, manualMode = false) && firedAt == null) {
				firedAt = step.simTime
			}
			if (!step.actionable) {
				workSince = null
				continue
			}
			val since = workSince ?: step.simTime.also { workSince = it }
			val idle = step.simTime - maxOf(since, lastCommand ?: Double.NEGATIVE_INFINITY)
			if (idle > longest) {
				longest = idle
				longestAt = step.simTime
			}
		}
		return IdleReplay(bound, longest, longestAt, firedAt)
	}

	/** The result of [idleReplay]. */
	data class IdleReplay(
		val bound: Double,
		val longestIdleSeconds: Double,
		val longestIdleEndsAt: Double,
		val firesAt: Double?
	)

	/** The longest own-exit wait of the run, or `null` when no train waited for its own exit. */
	fun longestOwnExitWait(): OwnExitWait? = ownExitWaits.maxByOrNull { it.waitSeconds }

	/**
	 * The longest own-exit wait read while the owner no longer awaited its planned departure (a ready train).
	 * Structurally equal to [longestOwnExitWait]: the shell records a wait only for a ready owner (see
	 * [OwnExitWait.ownerDwelling]), so the filter removes nothing. Kept while the open own-exit ruling is
	 * pending; the report should collapse the two columns when that ruling lands.
	 */
	fun longestReadyOwnExitWait(): OwnExitWait? =
		ownExitWaits.filterNot { it.ownerDwelling }.maxByOrNull { it.waitSeconds }

	companion object {
		/** The package whose WARN and ERROR lines [StallLogCapture] keeps. */
		const val SIM_PACKAGE: String = "cz.vutbr.fit.interlockSim.sim"

		/** The text of the 60 s stall WARN of `Train.waitForPathOrReportStall`. */
		const val STALL_WARN: String = "still waiting at"

		/** `Train`'s logger name (Issue #1675). */
		const val TRAIN_LOGGER: String = "cz.vutbr.fit.interlockSim.sim.Train"

		/** The text of a deferral line (Issue #1675). */
		const val STALL_DEFERRAL: String = "which progresses on its own"

		/** The text of a stop at the hard bound (Issue #1675). */
		const val STALL_BOUND: String = "passed the bound of"

		/** The texts of the 180 s error stops of `Train.waitForPathOrReportStall`. */
		val STALL_STOPS: List<String> = listOf("no entry route reserved at InOut", "no route extension at")

		private const val SECONDS_PER_MINUTE = 60.0

		/**
		 * The [p]-th percentile (nearest rank) of [values]; 0 for an empty list. Test-side convention: the
		 * production top-level `nearestRankPercentile` in `LatencyPercentiles.kt` (:dispatcher-agent,
		 * internal) returns `null` instead — absence is not zero — and that copy is unreachable from here.
		 */
		fun percentile(
			values: List<Int>,
			p: Double
		): Int {
			if (values.isEmpty()) return 0
			val sorted = values.sorted()
			val rank =
				kotlin.math
					.ceil(p / 100.0 * sorted.size)
					.toInt()
					.coerceIn(1, sorted.size)
			return sorted[rank - 1]
		}
	}
}
