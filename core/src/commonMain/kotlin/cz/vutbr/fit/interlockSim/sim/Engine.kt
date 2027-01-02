/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.ksimulantenbande.kdisco.Continuous
import cz.ksimulantenbande.kdisco.Process
import cz.ksimulantenbande.kdisco.Variable
import cz.ksimulantenbande.kdisco.dtMin
import cz.vutbr.fit.interlockSim.domain.MAXIMAL_TRAIN_ACCELERATION
import cz.vutbr.fit.interlockSim.domain.MINIMAL_TRAIN_DECELERATION
import cz.vutbr.fit.interlockSim.domain.brakingDistanceFrom
import cz.vutbr.fit.interlockSim.exceptions.requireSimulation
import cz.vutbr.fit.interlockSim.exceptions.requireSimulationNotNull
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.core.OrientedPathSeparator
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Train propulsion / braking process — formerly `Train.Motor`.
 *
 * Extends [Continuous] (not [LoopProcess]/`Process`) because train kinematics require
 * ODE integration via [derivatives]; [start]/[stop] gate integration per acceleration
 * phase. The project-level "continuous simulation not required" finding concerns
 * framework choice (DSOL vs kDisco), not Engine's internal physics.
 *
 * The private `terminate` flag mirrors the [LoopProcess] shutdown pattern — necessary
 * duplication, because Engine cannot inherit it (LoopProcess is Process-based, discrete).
 *
 * Extracted from [Train] as a top-level class (Issue #1059) so kinematics stay testable and
 * documentable without living inside the multi-thousand-line train process.
 *
 * See `docs/ENGINE_CONTINUOUS_RATIONALE.md` (issue #373; renamed Engine in #1059).
 *
 * @param host the owning train surface this engine drives
 */
internal class Engine(
	private val host: Host
) : Continuous() {
	companion object {
		private val logger = KotlinLogging.logger {}

		/**
		 * kDisco priority of the engine as a [Continuous]: strictly above the train's
		 * `SimpleIntegration`s (which keep the default `0.0`), so that [derivatives] writes each
		 * RK stage's acceleration before the velocity integration reads it (Issue #1126). Equal
		 * priorities run in activation order, and the train starts its integrations before the
		 * engine, which put the engine last. No other `Continuous` sets a priority.
		 */
		private const val CONTINUOUS_PRIORITY = 1.0

		/** The default tolerance of kDisco's `waitUntilCrossing`. */
		private const val DEFAULT_CROSSING_TOLERANCE = 1e-9

		/**
		 * A guard above this after a crossing wait means that the cause of the wake-up is gone. The root finder
		 * itself leaves at most its tolerance (1e-9), and a discrete exit term jumps between -1 and 1.
		 */
		private const val WAKE_UP_SLACK = 1e-6
	}

	/**
	 * Narrow train surface the engine needs. This interface is `internal`, so a public
	 * [Train] cannot implement it directly without publishing these members on its own
	 * public API. [Train] instead holds a private `EngineHost` adapter that implements
	 * [Host] and delegates to [Train]'s own private state, keeping [Variable] fields off
	 * the public Train API.
	 */
	internal interface Host {
		val trainNumber: Int

		val velocityVariable: Variable

		val accelerationVariable: Variable

		fun getVelocity(): Double

		fun distanceToSemaphore(): Double

		fun semaphoreToStopShortOf(): DynamicRailSemaphore?

		fun nextSemaphore(): OrientedPathSeparator?

		val currentSpeedLimitMps: Double

		val signalAheadAspect: Signal?

		val semaphoreStopClearanceMeters: Double

		fun reportDebug(message: String)
	}

	private var currentCondition: AccelerationStopCondition? = null
	private var targetSpeed: Double = 0.0
	private var accelerate: Boolean = false
	private var terminate = false

	/**
	 * Speed permitted on the leg from the signal passed to the signal ahead: the lower of the path limit and the
	 * aspect of the signal *passed*. [runUpTowardsStop] uses one half of it. Only a new leg sets it ([accelerateTo]
	 * with a `legSpeed`, [onWarning]); on an engine with no previous leg, a stand command also sets it, to `0.0`.
	 * A resume or a later command on the same leg does not, because their speed comes from the signal *ahead*.
	 */
	private var legSpeed: Double? = null

	/**
	 * Whether the current command is a later one on its leg and was given without a STOP ahead. Nobody gives such a
	 * leg a new command when the signal then goes to STOP, so the engine itself has to start the approach
	 * (Issue #2011). Never set for a commanded stand: that leg brakes already. The front's own restart from the stop
	 * line (`fireResume`) sets it too, but there [stoppedUnderCommand] does not let it end the leg.
	 */
	private var approachOnStop = false

	/**
	 * Set by [privateAccelerateTo] for the command it has just issued; consumed by [actions]
	 * when that command's iteration starts.
	 *
	 * A wake-up with no command pending is a surplus turn and must only passivate again. kDisco
	 * keeps `activate` and wait-notice wake-ups on separate channels (kdisco#73/#74), so a
	 * [cancelAccelerating] aimed at an engine parked in its wait resumes it twice: through the
	 * activate it issues and through the notice its `accelerate = false` satisfies. Without
	 * this flag the second turn re-ran [iteration] with the stale [currentCondition] — the engine
	 * started integrating towards its old target on a train whose velocity integration had been
	 * stopped, and stood there reporting a non-zero acceleration until the next real command
	 * (measured: 2.469 m/s² at a stand for an ownership conflict, `shuntingLoopAI`, 2026-09-13).
	 */
	private var commandPending = false

	/**
	 * The stop test of one engine leg, and how [derivatives] drives that leg. The name predates
	 * Issue #760, when this was the `Condition` a step poll tested.
	 *
	 * @property runUpRate a constant acceleration for the leg in place of the braking law;
	 *   `null` — every leg but an accelerating [resumeAtAspectCap] — keeps the law
	 */
	private class AccelerationStopCondition(
		val stopTest: AccelerationStopTest,
		val runUpRate: Double? = null
	)

	/**
	 * How much room phase 1 of [onWarning] still has, as a single margin that goes
	 * non-positive exactly when the phase must end (Issue #1014).
	 *
	 * Phase 1 runs the train up towards half the permitted speed; phase 2 then brakes it to
	 * a standstill. The margin is the smaller of two distances to that hand-over:
	 *
	 * - **half speed** — `targetSpeed / 2 - velocity`, the margin form of
	 *   [AccelerationStopTest.TO_HALF_SPEED]'s own condition;
	 * - **braking room** — what is left of the distance to the stop line after the textbook
	 *   braking distance at the deceleration bound, [brakingDistanceFrom].
	 *
	 * The braking-room term is what #1014 was missing. On a block too short for the ramp the
	 * train never reaches half speed, so [derivatives] eventually cleared `accelerate` when the
	 * remaining distance ran out. That ended the phase-1 wait *and* failed the `accelerate &&`
	 * guard in [iteration], so the braking phase was skipped and the train arrived at the signal
	 * at line speed, to be snapped to zero by `Front.fireStop`. Ending on the margin instead
	 * keeps `accelerate` true, so [iteration] enters phase 2 with the room it still needs.
	 *
	 * It aims at [clearanceStopLineDistance], the point phase 2 really brakes to (Issue #989) —
	 * the same rule [brakingTargetDistance] uses. Aiming at the signal itself would leave the
	 * phase one metre short of the room it needs and force a deceleration past the bound.
	 *
	 * The braking-room term is armed only while the train really does stop short of a
	 * restrictive signal. If the aspect clears during phase 1, [iteration] exits the phase
	 * immediately and resumes at the live aspect's speed cap, and brakes to the stop line again
	 * if the aspect turns restrictive before the resumed speed is reached. If the clearance is waived,
	 * [cz.vutbr.fit.interlockSim.sim.Train] cancels this wait and issues the replacement command.
	 *
	 * `-1.0` while `accelerate` is false ends the wait on a cancel or a re-command;
	 * `Front.fireStop` zeroes the velocity, which the half-speed term alone would never see.
	 *
	 * A non-positive remaining distance or velocity leaves the braking-room term out: those
	 * corners belong to the existing exits ([derivatives]' `s <= 0` branch).
	 */
	private fun approachMargin(): Double = legMargin(AccelerationStopTest.TO_HALF_SPEED, brakingRoomMargin())

	/**
	 * The guard of one engine-leg crossing wait (Issues #1014 and #760): `-1.0` while the leg is
	 * cancelled (`accelerate` false), else the smaller of [test]'s [AccelerationStopTest.margin]
	 * for the leg's [targetSpeed] and the host's velocity — non-positive exactly when the leg's
	 * speed target is met, the predicate the old step polls tested — and [exitTerm], the wait's
	 * one other exit. The wait's lambda calls it again on every evaluation.
	 */
	private fun legMargin(
		test: AccelerationStopTest,
		exitTerm: Double
	): Double = if (!accelerate) -1.0 else minOf(test.margin(targetSpeed, host.getVelocity()), exitTerm)

	/**
	 * Waits until the leg's [legMargin] for [test] and [exitTerm] crosses zero (Issue #760), then
	 * [clampStand]s. Tolerance `0.0`: the root finder returns a point on the satisfied side, so a
	 * leg that ends on a stand ends at `v <= 0`, never at a creep of up to the default 1e-9 m/s.
	 * At a stand the exit can be up to half a step late: [derivatives] holds `v` at 0 past the
	 * stand, so the guard is flat zero there and the first bisection probe past it ends the wait.
	 * The state there equals the state at the stand.
	 */
	private suspend fun awaitLeg(
		test: AccelerationStopTest,
		exitTerm: () -> Double
	) {
		awaitCrossing(tolerance = 0.0) { legMargin(test, exitTerm()) }
		clampStand()
	}

	/**
	 * `waitUntilCrossing` that parks again when its guard is positive at the wake-up (Issue #2011). Two events at one
	 * simulation time can clear the signal and return it to STOP before the engine gets its turn. Without the second
	 * look the wait ended for an aspect that is gone: a braking train then went idle and coasted towards the STOP.
	 */
	private suspend fun awaitCrossing(
		tolerance: Double = DEFAULT_CROSSING_TOLERANCE,
		guard: () -> Double
	) {
		do {
			waitUntilCrossing(tolerance = tolerance) { guard() }
		} while (!terminate && guard() > WAKE_UP_SLACK)
	}

	/**
	 * Sets a velocity at or below zero to exactly `0.0`, the value the dwell and reversal checks
	 * need. [derivatives] applies it on every evaluation; [awaitLeg] applies it once more after a
	 * crossing wait, whose last root-finder probe can leave `v` a hair below zero with [stop]
	 * about to follow, so no [derivatives] call would clamp it again.
	 */
	private fun clampStand() {
		if (host.velocityVariable.state <= 0.0) host.velocityVariable.state = 0.0
	}

	/** A discrete exit as a guard term: `-1.0` once [exit] holds, `1.0` before. */
	private fun exitWhen(exit: Boolean): Double = if (exit) -1.0 else 1.0

	/**
	 * The cruise arm's second exit: [boundedBrakingRoomMargin] (Issue #1057). A leg aimed at a
	 * stand (`targetSpeed == 0.0`) has no such exit, the same gate [brakingRoomGone] applies.
	 */
	private fun cruiseExitTerm(): Double = if (targetSpeed > 0.0) boundedBrakingRoomMargin() else 1.0

	/**
	 * [brakingRoomMargin] bounded by `1.0` for a crossing guard: an unarmed margin is +∞, and +∞
	 * must never reach the root finder as a crossing value.
	 */
	private fun boundedBrakingRoomMargin(): Double = minOf(brakingRoomMargin(), 1.0)

	override suspend fun actions() {
		while (true) {
			if (terminate) break
			if (commandPending) {
				commandPending = false
				iteration()
				if (terminate) break
			}
			passivate()
		}
	}

	private suspend fun iteration() {
		val cond = requireSimulationNotNull(currentCondition) { "Current condition must not be null during iteration" }
		accelerate = true
		logger.trace {
			"Train ${host.trainNumber} engine iteration: target speed $targetSpeed, " +
				"current velocity ${host.getVelocity()}"
		}
		start()

		// Every wait of a leg is located by root-finding (Issue #1014 for the approach; Issue #760
		// for the `accelerateTo` arm below, [resumeAtAspectCap] and [brakeToStopLine]), so no exit
		// is a whole step late. Each guard is a [legMargin], non-positive exactly when the
		// predicate a step poll used to test holds: the leg's speed margin and one more exit, a
		// discrete term at -1.0 or 1.0 ([exitWhen]). Here that term is [cruiseExitTerm] instead,
		// a distance the train closes continuously, so it is root-found like the speed. The three
		// #760 waits go through [awaitLeg], which also says how a stand ends.
		//
		// Each wait looks at its guard again when it wakes up and parks again if the cause is gone
		// ([awaitCrossing], Issue #2011). The code after the waits therefore reads only `terminate`,
		// `accelerate` and discrete aspect state.
		//
		// Cancellation composes as it did for `waitUntil`. [cancelAccelerating] clears
		// `accelerate` and activates; kDisco checks level crossings straight after that event, so
		// the guard is already -1.0 and the wait ends at the same instant. One of the two turns
		// returns from the wait; a re-command's iteration then starts from [commandPending] in
		// [actions], and the other turn only passivates again. [terminate] now really ends a
		// crossing wait: it reactivates, which drops the notice, where a plain `waitUntil`
		// re-tested its condition and parked again.
		val isHalfSpeedLeg = cond.stopTest == AccelerationStopTest.TO_HALF_SPEED
		if (isHalfSpeedLeg) {
			// The second term ends phase 1 the instant the signal this phase started short of
			// itself turns allowing, rather than only letting a clear relax the braking-room
			// term (Copilot review, PR #1033): [host.semaphoreToStopShortOf] only
			// distinguishes allowing from non-allowing, so a clear to a restrictive-but-allowing
			// aspect (S30/S40) looked identical to a clear to FREE — phase 1 kept running toward
			// half of the pre-clear `targetSpeed`, which can be well above the new aspect's own
			// permitted speed by the time the train reaches it.
			//
			// Deliberately [restrictiveSignalCleared], not `semaphoreToStopShortOf() == null`:
			// the latter also goes null when clearance is waived for an unrelated
			// reason (the route past the signal was lost), which the front already re-commands
			// externally via `cancelAccelerating()` — reacting to it here
			// too raced that path and broke the Issue #989 clearance-stop and mid-journey
			// no-path tests. Reading the captured semaphore's own aspect sidesteps the waiver
			// entirely: it is unaffected by the waived flag.
			awaitCrossing { minOf(approachMargin(), exitWhen(restrictiveSignalCleared())) }
		} else {
			// Also ends when a restrictive aspect has left no braking room (Issue #1057): the leg
			// was commanded while the signal allowed, so nothing else would ever brake it.
			// A later command on the leg also ends when the signal goes to STOP under it (Issue #2011).
			awaitLeg(cond.stopTest) { minOf(cruiseExitTerm(), exitWhen(stoppedUnderCommand())) }
		}

		// `!terminate` because [terminate] now really does end the wait above (it reactivates
		// rather than activates): without it an engine torn down mid-approach would answer by
		// entering the braking phase and parking again instead of leaving the loop.
		// The cruise leg has reached its speed and would now go idle, deaf to an aspect that
		// turns restrictive while the train coasts at line speed (Issue #1057).
		if (
			!terminate &&
			accelerate &&
			!isHalfSpeedLeg &&
			targetSpeed > 0.0 &&
			host.nextSemaphore() is DynamicRailSemaphore
		) {
			if (stoppedUnderCommand()) {
				runApproachLoop(runningOn = false, runUpFirst = true)
			} else if (watchForLateRestrictiveAspect()) {
				runApproachLoop(runningOn = false)
			}
		}
		if (!terminate && accelerate && isHalfSpeedLeg) {
			// From here to the end of the leg the aspect may change any number of times, and each
			// change hands the engine over: a clear resumes the run at the live aspect's cap, a
			// return to a restrictive aspect brakes to the stop line again. Phase 1 may already
			// have seen a clear, hence the starting state — resuming immediately instead of
			// continuing toward half of the pre-clear target. Resuming without watching for the
			// return let a train accelerate into a signal back at danger and be snapped to zero
			// at the clearance line from 34 m/s (PR #1033 review).
			runApproachLoop(runningOn = restrictiveSignalCleared())
		}

		accelerate = false
		stop()
		host.accelerationVariable.state = 0.0
	}

	/**
	 * Hands the engine over on each aspect change until the leg ends: a clear resumes the run at
	 * the live aspect's cap, a return to a restrictive aspect brakes to the stop line.
	 *
	 * A resumed run that reaches its cap — half-way to the signal, see the speed-law section of
	 * [resumeAtAspectCap] — does not end the leg either (Issue #1087): going idle
	 * there left the engine deaf to an aspect turning restrictive while the train coasts at the
	 * resumed cap — line speed after a clear to FREE — the Issue #1057 defect class on the
	 * resume path into it. [watchForLateRestrictiveAspect] is re-armed instead, inside the
	 * engine's own process (a second engine command in the same instant would be the kdisco#73
	 * shape), and a restrictive flip that exhausts the braking room hands over to the braking
	 * phase like any other aspect change in this loop.
	 *
	 * A resumed run whose signal returns to STOP before it reaches its cap can be slow and far from the signal. The
	 * braking law alone would then hold it at a crawl over the whole distance left (Issue #2011), so such a run first
	 * gets a new run-up ([runUpTowardsStop]). The first braking of the loop never does: phase 1 of [onWarning] was its
	 * run-up, or the late-aspect watch ended because the braking room was gone. After that watch the same holds.
	 *
	 * @param runningOn whether the leg starts in the resumed state (the aspect already allows)
	 * @param runUpFirst whether the first braking gets a new run-up too: the signal went to STOP under a later command
	 *   on the leg, which is the same case as a STOP under a resumed run
	 */
	private suspend fun runApproachLoop(
		runningOn: Boolean,
		runUpFirst: Boolean = false
	) {
		var running = runningOn
		var runUpNext = runUpFirst
		while (true) {
			val aspectChanged =
				if (running) {
					// No `targetSpeed > 0` or `DynamicRailSemaphore` guard here, unlike the
					// `iteration` arm: an allowing aspect's cap is positive, so `targetSpeed > 0`
					// holds on this path, the resumed leg implies a `DynamicRailSemaphore` ahead,
					// and `brakingRoomGone()`/`brakingRoomMargin()` re-guard both anyway.
					runUpNext = resumeAtAspectCap()
					runUpNext || (!terminate && accelerate && watchForLateRestrictiveAspect())
				} else {
					// The flags are read again after the run-up: a cancel or a terminate ends it too, and a
					// terminated engine must not park in the braking wait.
					(runUpNext && runUpTowardsStop()) || (!terminate && accelerate && brakeToStopLine())
				}
			if (!aspectChanged) break
			running = !running
		}
	}

	/**
	 * Whether the signal ahead is at STOP now, under a command that was given while it was not ([approachOnStop]).
	 *
	 * Never from the stop line on ([atStopLine]).
	 */
	private fun stoppedUnderCommand(): Boolean = approachOnStop && host.semaphoreToStopShortOf() != null && !atStopLine()

	/**
	 * Whether the front is at the clearance stop line or past it. It has left its hold there, and nothing commands the
	 * engine again before the signal. A leg that runs must therefore not end or brake for a STOP: it has to bring the
	 * train to the signal (Issue #2011). A train held at the line stands `dtMin` before it, hence the `2 * dtMin`.
	 */
	private fun atStopLine(): Boolean = clearanceStopLineDistance() <= 2 * dtMin

	/**
	 * Whether a restrictive aspect ahead has left no more braking room than the deceleration bound
	 * needs to reach the clearance stop line (Issue #1057) — the same rule [approachMargin] applies
	 * to a leg commanded at danger, here for every other leg.
	 */
	private fun brakingRoomGone(): Boolean = accelerate && targetSpeed > 0.0 && brakingRoomMargin() <= 0.0

	/**
	 * Keeps a finished leg listening for a restrictive aspect (Issue #1057). Armed both after
	 * a leg commanded by [accelerateTo] reaches its speed ([iteration]) and after a leg the
	 * engine resumed itself reaches the live aspect's cap ([runApproachLoop], Issue #1087).
	 *
	 * The engine commanded for a leg goes idle once the leg's speed is reached, and an idle
	 * engine evaluates no [derivatives]: a signal turning restrictive while the train coasts at
	 * line speed would be met at the clearance line by `Front.fireStop` snapping it to zero.
	 * The braking law itself needs no command — [brakingTargetDistance] already aims it at the
	 * stop line for a stand at a restrictive signal — only something to start it at the right
	 * moment. That is this wait, on the same [brakingRoomMargin] the two-phase approach uses; it is
	 * the engine's *own* process resuming, not a second command, so it cannot be the kdisco#73
	 * double command. `accelerate` stays true throughout so a real command ends the wait through
	 * [cancelAccelerating], exactly as it ends the approach wait.
	 *
	 * @return `true` when the braking room is gone and the engine is running again, ready to brake
	 */
	private suspend fun watchForLateRestrictiveAspect(): Boolean {
		if (!brakingRoomGone()) {
			stop()
			host.accelerationVariable.state = 0.0
			awaitCrossing { if (accelerate) boundedBrakingRoomMargin() else -1.0 }
			if (terminate || !accelerate) return false
			start()
		}
		// The crossing above is the only wake reason left, but kDisco's root finder may land
		// up to its tolerance on the positive side: re-testing [brakingRoomGone] here could
		// read a margin in (0, ~1e-9] as "room left", idle the engine, and let the train coast
		// into the very snap this watch exists to prevent (Issue #1057 review).
		return !terminate
	}

	/**
	 * Room left to the clearance stop line after the textbook braking distance at the
	 * deceleration bound, `distance - brakingDistanceFrom(v)`; non-positive exactly
	 * when the train must start braking now to stand there (Issues #1014, #1057, #1056).
	 *
	 * [Double.POSITIVE_INFINITY] while it is not armed: no restrictive signal to stop short of, or a
	 * train at the stop line ([atStopLine]) or without speed — those corners belong to the existing exits
	 * ([derivatives]' `s <= 0` branch and the front's clearance gate).
	 */
	private fun brakingRoomMargin(): Double {
		if (host.semaphoreToStopShortOf() == null) return Double.POSITIVE_INFINITY
		val remaining = clearanceStopLineDistance()
		val speed = host.getVelocity()
		if (atStopLine() || speed <= 0) return Double.POSITIVE_INFINITY
		return remaining - brakingDistanceFrom(speed)
	}

	/**
	 * Whether the signal phase 1 started short of has itself turned allowing.
	 *
	 * `onWarning` is only ever commanded when [Host.nextSemaphore] is non-allowing (the `else`
	 * branch of the front's accelerate-to-signal), so this starts `false` and can only become
	 * `true` by that same semaphore's own aspect changing — unlike [Host.semaphoreToStopShortOf],
	 * which also goes `null` when clearance is waived for the unrelated route-lost reason the
	 * front already re-commands externally.
	 */
	private fun restrictiveSignalCleared(): Boolean =
		(host.nextSemaphore() as? DynamicRailSemaphore)?.signal?.isAllowing() == true

	/**
	 * Resumes the run at the live aspect's permitted speed, capped against
	 * [Host.currentSpeedLimitMps] exactly as the front caps it before commanding the engine —
	 * [Host.currentSpeedLimitMps] is deliberately aspect-independent (the physical track
	 * constraint only), so using it alone would let the train pass a restrictive-but-allowing
	 * aspect (S30/S40) above its permitted speed.
	 *
	 * Called only once the signal ahead is known to be showing something allowing — either
	 * [restrictiveSignalCleared] or `semaphoreToStopShortOf() == null` in the caller — so
	 * [Host.signalAheadAspect] must not be `null` here.
	 *
	 * The wait also ends when the aspect turns restrictive again before the resumed speed is
	 * reached. Waiting for the speed alone kept `targetSpeed` positive, so the train accelerated
	 * towards a signal back at danger and the front gate snapped it to zero at the clearance line
	 * (PR #1033 review). Once the resumed speed is reached the leg does not go
	 * idle either: [runApproachLoop] re-arms the late-aspect watch (Issue #1087), so a
	 * restrictive flip while the train coasts at the resumed cap is braked for exactly like one
	 * on a leg commanded by `accelerateTo` (Issue #1057).
	 *
	 * ## Speed law of the resumed leg (Issue #1087 decision)
	 *
	 * An **accelerating** resume does not use the braking law aimed at the signal. That law,
	 * `a = (T² − v²) / (2s)`, holds `(T² − v²) / s` constant along a leg, so it reaches its
	 * target only *at* the signal: a resumed train never ran at its cap anywhere in the block,
	 * and the watch armed after the cap could never run. Instead the leg runs up at
	 * [resumedRunUpRate] — the constant rate the same law gives when aimed at **half** the
	 * distance left at the resume instant, bounded by [MAXIMAL_TRAIN_ACCELERATION] — reaches
	 * the cap half-way and coasts at it, leaving the second half of the distance for the watch
	 * to brake in.
	 *
	 * - *Why this law.* A driver who sees the signal clear runs up to the permitted speed and
	 *   then holds it; spreading the run-up exactly to the signal is an artefact of the aim
	 *   point, not a train property. Aiming half-way keeps the model's geometry-driven law and
	 *   its bound (at most twice the old run-up rate) instead of introducing a traction
	 *   constant the model does not have — a fixed rate at the 4 m/s² bound is several times
	 *   what a real train manages. Aiming at the braking point of the cap was rejected:
	 *   the aspect allows, so there is no stand to brake for, and a leg that reaches its cap
	 *   exactly where the braking room runs out leaves the watch nothing to do.
	 * - *Why a fixed rate rather than the law re-aimed every step.* The law aimed at a moving
	 *   half-way point gives the same constant rate in exact arithmetic, but reaches `v = T`
	 *   and `s = 0` in the same step: `(T² − v²) / (2s)` degenerates to `0 / 0` there, and a
	 *   step that reaches `s ≤ 0` first takes [derivatives]' leg-ending branch, clearing
	 *   `accelerate` — the watch would then never arm, the very hole it closes. A rate fixed at
	 *   the resume instant has no singular point, and the leg ends where the velocity crosses
	 *   the cap, root-found on [AccelerationStopTest.ACCELERATION_ENDED]'s margin (Issue #760).
	 * - *What stays.* A **decelerating** resume (the cap below the current speed) keeps the
	 *   law aimed at the signal: the aspect's permitted speed applies at the signal, and
	 *   slowing over the whole distance left reaches it with no coasting state for a watch to
	 *   cover. In a block too short to reach the cap at the bound, [derivatives]' `s <= 0`
	 *   branch ends the leg at the signal exactly as before. Legs commanded by [accelerateTo],
	 *   both [onWarning] phases and the braking to the stop line are unchanged.
	 *
	 * @return `true` when the aspect turned restrictive again while this leg is still the engine's
	 *   command — the caller then brakes to the stop line
	 */
	private suspend fun resumeAtAspectCap(): Boolean {
		val aspect =
			requireSimulationNotNull(host.signalAheadAspect) {
				"Train ${host.trainNumber}: no signal aspect ahead when resuming"
			}
		val resumeSpeed = minOf(host.currentSpeedLimitMps, aspect.allowedSpeed())
		logger.trace { "Train ${host.trainNumber} engine: aspect cleared, resuming to $resumeSpeed" }
		targetSpeed = resumeSpeed
		// Same stop-test choice [accelerateTo] makes: a capped target below the current
		// velocity must decelerate to it, not complete immediately.
		val resuming =
			if (resumeSpeed > host.getVelocity()) {
				AccelerationStopCondition(AccelerationStopTest.ACCELERATION_ENDED, resumedRunUpRate(resumeSpeed))
			} else {
				AccelerationStopCondition(AccelerationStopTest.DECELERATION_ENDED)
			}
		currentCondition = resuming
		awaitLeg(resuming.stopTest) { exitWhen(host.semaphoreToStopShortOf() != null) }
		return !terminate && accelerate && host.semaphoreToStopShortOf() != null
	}

	/**
	 * Constant run-up rate of an accelerating [resumeAtAspectCap] leg: the braking law
	 * `(T² − v²) / (2s)` aimed at half the distance [brakingTargetDistance] has left now, that
	 * is `(T² − v²) / s`, bounded by [MAXIMAL_TRAIN_ACCELERATION]. See the speed-law section of
	 * [resumeAtAspectCap] for why.
	 *
	 * `null` — the law aimed at the signal — when no distance is left: [derivatives]' `s <= 0`
	 * branch then ends the leg, as it would for any other leg.
	 *
	 * @param target the resumed speed, above the current velocity
	 */
	private fun resumedRunUpRate(target: Double): Double? {
		val distance = brakingTargetDistance()
		if (distance <= 0.0) return null
		val speed = host.getVelocity()
		return minOf((target - speed) * (target + speed) / distance, MAXIMAL_TRAIN_ACCELERATION.toDouble())
	}

	/**
	 * A new run-up towards a signal that returned to STOP under a resumed run (Issue #2011): phase 1 of [onWarning]
	 * once more, by the same law, up to half of [legSpeed].
	 *
	 * It ends at half speed, when the braking room is gone, when the signal clears, or on a cancel. A run that is
	 * already at half speed, or has no room, ends it at once and is braked from where it is. Inside the clearance
	 * there is no run-up at all: [brakingRoomMargin] is not armed there.
	 *
	 * @return `true` when the aspect cleared while this leg is still the engine's command -- the caller then resumes
	 *   the run; `false` when the caller must brake, or the leg is over
	 */
	private suspend fun runUpTowardsStop(): Boolean {
		if (atStopLine()) return false
		targetSpeed = requireSimulationNotNull(legSpeed) { "A leg must have a speed before its signal returns to STOP" }
		logger.trace { "Train ${host.trainNumber} engine: signal back at STOP, new run-up towards half of $targetSpeed" }
		val runUp = AccelerationStopCondition(AccelerationStopTest.TO_HALF_SPEED)
		currentCondition = runUp
		awaitLeg(runUp.stopTest) { minOf(boundedBrakingRoomMargin(), exitWhen(host.semaphoreToStopShortOf() == null)) }
		return !terminate && accelerate && host.semaphoreToStopShortOf() == null
	}

	/**
	 * Phase 2 of [onWarning]: brakes the train to a stand at the clearance stop line.
	 *
	 * The condition is published so [derivatives] sees a decelerating phase and applies the
	 * [MINIMAL_TRAIN_DECELERATION] bound to it; an inline condition left it clamping this phase as if it
	 * were still accelerating (Issue #1014).
	 *
	 * The wait also ends when the aspect clears before the stand. [derivatives] re-reads
	 * [Host.semaphoreToStopShortOf] every step and does move the aim point back to the signal, but
	 * `targetSpeed` would stay latched at zero and the train would still brake to a crawl in front
	 * of a signal showing proceed (PR #1033 review).
	 *
	 * @return `true` when the aspect cleared before the stand while this leg is still the engine's
	 *   command — the caller then resumes the run, the same recovery the front issues for a train
	 *   already stopped
	 */
	private suspend fun brakeToStopLine(): Boolean {
		targetSpeed = 0.0
		logger.trace { "Train ${host.trainNumber} engine: deceleration phase to stand, target $targetSpeed" }
		val braking = AccelerationStopCondition(AccelerationStopTest.DECELERATION_ENDED)
		currentCondition = braking
		// `targetSpeed` is 0.0, so the speed term is the velocity itself.
		awaitLeg(braking.stopTest) { exitWhen(host.semaphoreToStopShortOf() == null) }
		return !terminate && accelerate && host.semaphoreToStopShortOf() == null
	}

	private fun privateAccelerateTo(
		speed: Double,
		test: AccelerationStopTest
	) {
		requireSimulation(speed >= 0) { "Speed must be non-negative: $speed" }
		targetSpeed = speed
		currentCondition = AccelerationStopCondition(test)
		commandPending = true
		cancelAccelerating()
		Process.activate(this)
	}

	/**
	 * Change speed toward [speed], choosing acceleration or deceleration stop test from the
	 * current velocity.
	 *
	 * @param speed target speed in m/s (non-negative)
	 * @param legSpeed for the first command of a leg, the speed permitted on it by the path and by the signal passed;
	 *   `null` for a later command on the same leg, which keeps the speed of the leg (on the engine's first command
	 *   ever, the command's own speed seeds it)
	 */
	fun accelerateTo(
		speed: Double,
		legSpeed: Double? = null
	) {
		logger.debug {
			"Train ${host.trainNumber} engine: accelerate to speed $speed, current velocity ${host.getVelocity()}"
		}
		host.reportDebug("in on warning")
		this.legSpeed = legSpeed ?: this.legSpeed ?: speed
		approachOnStop = legSpeed == null && speed > 0.0 && host.semaphoreToStopShortOf() == null
		privateAccelerateTo(
			speed,
			if (speed > host.getVelocity()) {
				AccelerationStopTest.ACCELERATION_ENDED
			} else {
				AccelerationStopTest.DECELERATION_ENDED
			}
		)
	}

	/**
	 * Two-phase approach for a restrictive aspect: ramp toward half of [normalSpeed], then brake
	 * to a stand at the clearance stop line.
	 *
	 * @param normalSpeed permitted line speed used as the phase-1 target base
	 */
	fun onWarning(normalSpeed: Double) {
		logger.debug {
			"Train ${host.trainNumber} engine: warning mode, target speed $normalSpeed, current velocity ${host.getVelocity()}"
		}
		host.reportDebug("in on warning $normalSpeed")

		requireSimulation(host.getVelocity() >= 0) { "Velocity must be non-negative in onWarning" }
		legSpeed = normalSpeed
		approachOnStop = false
		privateAccelerateTo(normalSpeed, AccelerationStopTest.TO_HALF_SPEED)
	}

	/**
	 * Cancels the current acceleration phase if one is active.
	 */
	fun cancelAccelerating() {
		if (accelerate) {
			accelerate = false
			Process.activate(this)
		}
	}

	/**
	 * Reactivates rather than activates: kDisco absorbs a `Process.activate` aimed at a
	 * process parked in a crossing wait, so the phase-1 wait would survive teardown and its
	 * guard would keep being evaluated — on a train whose reservations are already released —
	 * for the rest of the run. `Process.reactivate` drops the pending notice and resumes now,
	 * and the resumed loop leaves through the existing `terminate` checks. Not a new activate
	 * call site (kdisco#73): the one that was here is replaced.
	 */
	override fun terminate() {
		terminate = true
		if (!terminated()) Process.reactivate(this)
	}

	/**
	 * Starts the engine's continuous part at [CONTINUOUS_PRIORITY]. The guard is re-evaluated on
	 * every start; outside the first leg it normally already holds, and the priority field then
	 * survives every later [stop]/[start] pair, so each re-insertion lands ahead of the velocity
	 * integration. kDisco's `setPriority` needs an active discrete context, which [start] always
	 * has in production (it is reached only from the engine's own `actions()` turn), and the
	 * engine is out of the active list at that moment (every leg ends with [stop]), so the call
	 * only records the priority.
	 *
	 * Deviation from the base contract: `Continuous.start()` no-ops when no discrete context is
	 * active, but [setPriority] throws in that situation. An engine started from outside a
	 * simulation turn therefore throws instead of no-op-ing — that misuse path is a defect, and
	 * failing loudly there is intended.
	 */
	override fun start(): Continuous {
		if (!accelerate) return this
		if (getPriority() != CONTINUOUS_PRIORITY) setPriority(CONTINUOUS_PRIORITY)
		return super.start()
	}

	/**
	 * Distance the braking law `a = (target² − v²) / (2s)` is aimed at.
	 *
	 * Normally [Host.distanceToSemaphore] — the point the train is authorised to run to. While
	 * the engine is bringing the train to a **stand** (`targetSpeed == 0`) in front of a
	 * **restrictive** signal, the target moves back by [Host.semaphoreStopClearanceMeters] so
	 * the existing law decelerates the train to that point instead of onto the separator
	 * (Issue #989). No new braking code: only the aiming point changes.
	 *
	 * Deliberately **not** applied while `targetSpeed > 0`. That is [onWarning]'s first
	 * phase, whose job is to run up to half the permitted speed before the braking phase
	 * begins; retargeting it would change that profile — and with it every timing baseline
	 * — for no benefit, since the phase never brakes.
	 *
	 * Clamped at zero. Once the front is inside the clearance (a signal that turned
	 * restrictive late) a negative `s` would flip the sign of the deceleration and make the
	 * train *accelerate* into the signal; zero instead takes [derivatives]' existing
	 * "stop accelerating" branch.
	 *
	 * [Host.distanceToSemaphore] itself is left alone on purpose: braking must keep measuring to
	 * the signal, while the port publishes distance-to-signal-ahead separately (Issue #1061).
	 *
	 * An accelerating [resumeAtAspectCap] leg is not driven by the law; it only reads this
	 * distance once, at the resume instant, to fix its run-up rate ([resumedRunUpRate]), and
	 * through [derivatives]' `s <= 0` branch, which still ends it at the signal.
	 */
	private fun brakingTargetDistance(): Double {
		val distance = host.distanceToSemaphore()
		if (targetSpeed > 0.0) return distance
		if (host.semaphoreToStopShortOf() == null) return distance
		return clearanceStopLineDistance()
	}

	/**
	 * Distance the front still has to run before the clearance stop line — the one place the
	 * engine decides where "a clearance short of the signal" is.
	 *
	 * [brakingTargetDistance] aims the braking law at it and [approachMargin] measures the
	 * braking room against it, so the guard that ends phase 1 and the target phase 2 brakes to
	 * are the same point by construction (Issue #1014; the invariant [Host.semaphoreToStopShortOf]
	 * documents).
	 *
	 * Clamped at zero: once the front is inside the clearance a negative distance would flip the
	 * sign of the deceleration and make the train accelerate into the signal.
	 *
	 * Distinct from the front's distance-to-clearance helper, which subtracts a further `dtMin` of
	 * slack because its gate must be seen to go non-positive by an asymptotic approach.
	 */
	private fun clearanceStopLineDistance(): Double =
		maxOf(0.0, host.distanceToSemaphore() - host.semaphoreStopClearanceMeters)

	/**
	 * The engine's acceleration: the braking law `a = (T² − v²) / (2s)` aimed at
	 * [brakingTargetDistance] and clamped to the deceleration or acceleration bound — or, for
	 * an accelerating [resumeAtAspectCap] leg, that leg's constant
	 * [AccelerationStopCondition.runUpRate]. Every leg ends once no distance is left.
	 */
	override fun derivatives() {
		// Clamp acceleration/deceleration to physical bounds.
		val s: Double = brakingTargetDistance()
		if (s <= 0) {
			accelerate = false
			return
		}
		clampStand()

		val runUpRate = currentCondition?.runUpRate
		if (runUpRate != null) {
			host.accelerationVariable.state = runUpRate
			return
		}
		val a: Double =
			((targetSpeed - host.velocityVariable.state) * (targetSpeed + host.velocityVariable.state)) / (2 * s)
		host.accelerationVariable.state =
			if (requireNotNull(currentCondition) { "currentCondition must be set" }.stopTest.isDecelerate()) {
				maxOf(a, MINIMAL_TRAIN_DECELERATION.toDouble())
			} else {
				minOf(a, MAXIMAL_TRAIN_ACCELERATION.toDouble())
			}
	}
}

/**
 * Stop-condition family for an [Engine] acceleration phase.
 *
 * @param decelerate `true` when the phase is a braking phase (target at or below velocity)
 */
internal enum class AccelerationStopTest(
	private val decelerate: Boolean
) {
	/** Phase ends when velocity reaches the (higher) target speed. */
	ACCELERATION_ENDED(false),

	/**
	 * Phase-1 of the restrictive approach: ends when velocity reaches half the target, or earlier
	 * via the engine's approach-margin wait.
	 */
	TO_HALF_SPEED(false),

	/** Phase ends when velocity has fallen to the (lower) target speed. */
	DECELERATION_ENDED(true);

	/** Whether this stop test describes a decelerating phase. */
	fun isDecelerate(): Boolean = decelerate

	/**
	 * The phase's velocity-based completion test as a signed margin (Issue #760): non-positive
	 * exactly when the phase is complete — velocity at or above the target, at or below it for a
	 * decelerating phase, at or above half of it for [TO_HALF_SPEED]. The crossing waits end on
	 * it. It replaced the Boolean `condition()` the step polls tested: `x - y <= 0` holds exactly
	 * when `x <= y`, and halving is exact for normal doubles, so the margin ends on the same
	 * predicate (`EngineExtractionTest.marginMirrorsCondition` keeps the old one as a reference).
	 *
	 * @param targetSpeed commanded target
	 * @param velocity current train velocity
	 */
	fun margin(
		targetSpeed: Double,
		velocity: Double
	): Double =
		when (this) {
			ACCELERATION_ENDED -> targetSpeed - velocity
			DECELERATION_ENDED -> velocity - targetSpeed
			TO_HALF_SPEED -> targetSpeed / 2.0 - velocity
		}
}
