/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.watchdog

/**
 * The pure state machine of the run watchdog's engine-liveness trigger (Issue #1485, trigger 1; ruling R1): it
 * reads no clock and starts no thread. [EngineLivenessGuard] feeds it the time of each check.
 *
 * At each [check] it
 * 1. does not count the wall time since the previous check while the run is exempt ([exempt]: paused, or an open
 *    SEMI_AUTO approval modal);
 * 2. adds the simulated time advanced since the previous check, Δsim, to the budget, at
 *    `floorSecondsPerSimSecond + margin × pace` wall seconds per simulated second, with the [pace] in force at that
 *    check;
 * 3. fires when the run's counted wall time is past `floorSeconds` plus that budget **and** simulated time did not
 *    advance since the previous check. A run that is over its budget but still advancing is slow, not dead: the
 *    sweep's per-run timeout and the operator remain the stop for slowness.
 *
 * The budget is summed over the simulated time reached so far, not over the run's end time (a refinement of the
 * ADR's `pace × endTime × margin`): it gives the same bound at the end of the run and a tighter one before it, and
 * it also covers a run with no end time.
 *
 * After a fire, [check] answers [Verdict.GRACE_EXPIRED] once, when the run has not returned
 * ([markReturned]) [WatchdogSettings.graceSeconds] after the fire.
 *
 * @param settings The trigger's settings; with [WatchdogSettings.engineLiveness] off it never fires.
 * @param heartbeat The simulated time the run publishes.
 * @param pace Wall seconds per simulated second the run is allowed at this moment (0 for an unpaced run).
 * @param exempt Whether the run is exempt from the wall clock at this moment.
 * @param startNanos The wall clock at the start of the run, in nanoseconds.
 * @since Issue #1485 (Goal 9B SP5.12)
 */
class EngineLivenessWatchdog(
	private val settings: WatchdogSettings,
	private val heartbeat: RunHeartbeat,
	private val pace: () -> Double,
	private val exempt: () -> Boolean,
	startNanos: Long
) {
	/** The answer of one [check]. */
	enum class Verdict {
		/** Nothing to do. */
		RUNNING,

		/** Simulated time stopped advancing past the budget: cancel the run. Answered once. */
		FIRED,

		/** The cancelled run did not return within the grace period: write the run JSON, then exit. Answered once. */
		GRACE_EXPIRED
	}

	private enum class State { WATCHING, FIRED, DONE }

	private val startNanos: Long = startNanos
	private var lastCheckNanos: Long = startNanos
	private var exemptNanos: Long = 0L
	private var lastSimTime: Double = heartbeat.simTime
	private var budgetSeconds: Double = settings.floorSeconds
	private var firedAtNanos: Long = 0L
	private var state: State = if (settings.engineLiveness) State.WATCHING else State.DONE

	/** The run returned: from now on [check] answers [Verdict.RUNNING]. */
	fun markReturned() {
		state = State.DONE
	}

	/** One check at wall time [nowNanos]; see the class KDoc. */
	fun check(nowNanos: Long): Verdict {
		val exemptNow = exempt()
		if (exemptNow) exemptNanos += nowNanos - lastCheckNanos
		lastCheckNanos = nowNanos
		val simTime = heartbeat.simTime
		val advanced = simTime != lastSimTime
		if (simTime > lastSimTime) {
			budgetSeconds += (settings.floorSecondsPerSimSecond + settings.margin * pace()) * (simTime - lastSimTime)
		}
		lastSimTime = simTime
		return when (state) {
			State.WATCHING -> {
				val counted = (nowNanos - startNanos - exemptNanos) / NANOS_PER_SECOND
				if (!advanced && !exemptNow && counted > budgetSeconds) {
					state = State.FIRED
					firedAtNanos = nowNanos
					Verdict.FIRED
				} else {
					Verdict.RUNNING
				}
			}
			State.FIRED ->
				if ((nowNanos - firedAtNanos) / NANOS_PER_SECOND >= settings.graceSeconds) {
					state = State.DONE
					Verdict.GRACE_EXPIRED
				} else {
					Verdict.RUNNING
				}
			State.DONE -> Verdict.RUNNING
		}
	}

	private companion object {
		const val NANOS_PER_SECOND: Double = 1_000_000_000.0
	}
}
