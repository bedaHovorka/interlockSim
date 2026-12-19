/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.exceptions

/**
 * Why the run watchdog of Issue #1485 ended a run; each one is its own end cause of the run JSON. The dispatcher
 * failure bound of Issue #1585 ends a run the same way, at the control step, with its own constant.
 *
 * @since Issue #1485 (Goal 9B SP5.12)
 */
enum class WatchdogStopCause {
	/**
	 * Trigger 1, engine liveness: wall time passed beyond the budget while simulated time did not advance
	 * (the kDisco F1 shape). Producer: the engine-liveness guard of #1485 PR B.
	 */
	ENGINE_STALLED,

	/**
	 * Trigger 2, idle work: some train had actionable work and no command was carried out for longer than the
	 * idle bound, counted in simulated seconds at the control step (`IdleWorkWatchdog`).
	 */
	DISPATCHER_IDLE,

	/**
	 * The dispatcher failure bound (Issue #1585, closing #1574): the dispatcher thread or the routing thread failed
	 * too often in a row (an exception that escaped a driver cycle or a routing batch; a silent LLM cycle is no
	 * failure). The failing thread only requests the end; the simulation thread ends the run at its next control
	 * step, so a paused run ends after its resume. Producer: `DispatcherRuntime`.
	 */
	DISPATCHER_FAILURE_BOUND
}

/**
 * The run watchdog of Issue #1485 ended the run. The run ran and its run end was delivered, so its run record
 * exists; a caller records the end cause [stopCause] and the run is never clean.
 *
 * Not a [ProcessFailedException]: no process failed. `SimulationContext.run()` throws it after the run end, and
 * only when no process failure was recorded (a process failure wins if both happen).
 *
 * @property simTime The simulated time at which the watchdog ended the run.
 * @property stopCause Which trigger ended the run.
 * @since Issue #1485 (Goal 9B SP5.12)
 */
sealed class WatchdogStopException(
	val simTime: Double,
	val stopCause: WatchdogStopCause,
	message: String,
	cause: Throwable? = null
) : SimulationException(Severity.FATAL, message, cause, null) {
	companion object {
		/** The exception [SimulationContext.run][cz.vutbr.fit.interlockSim.context.SimulationContext] throws for [cause]. */
		fun of(
			cause: WatchdogStopCause,
			simTime: Double
		): WatchdogStopException =
			when (cause) {
				WatchdogStopCause.ENGINE_STALLED -> EngineStalledException(simTime)
				WatchdogStopCause.DISPATCHER_IDLE -> DispatcherIdleException(simTime)
				WatchdogStopCause.DISPATCHER_FAILURE_BOUND -> DispatcherFailureBoundException(simTime)
			}
	}
}

/**
 * Trigger 2 of the run watchdog ended the run at [simTime]: work stayed undone for longer than the idle bound
 * (Issue #1485). The run ran and its run end was delivered.
 */
class DispatcherIdleException(
	simTime: Double
) : WatchdogStopException(
		simTime,
		WatchdogStopCause.DISPATCHER_IDLE,
		"The run watchdog ended the run at t=$simTime: no command was carried out while work was pending (Issue #1485)"
	)

/**
 * The dispatcher failure bound ended the run at [simTime] (Issue #1585): the dispatcher thread or the routing thread
 * failed too often in a row. The run ran and its run end was delivered.
 */
class DispatcherFailureBoundException(
	simTime: Double
) : WatchdogStopException(
		simTime,
		WatchdogStopCause.DISPATCHER_FAILURE_BOUND,
		"The dispatcher failure bound ended the run at t=$simTime: a dispatcher thread failed too often in a row " +
			"(Issue #1585)"
	)

/**
 * Trigger 1 of the run watchdog ended the run at [simTime]: simulated time stopped advancing while wall time ran
 * past the budget (Issue #1485). The run ran and its run end was delivered.
 *
 * @param cause A failure the cancelled kernel surfaced instead of returning (`null` when it returned): the run
 *   still ends as engine stalled, and the failure is kept as the cause.
 */
class EngineStalledException(
	simTime: Double,
	cause: Throwable? = null
) : WatchdogStopException(
		simTime,
		WatchdogStopCause.ENGINE_STALLED,
		"The run watchdog ended the run at t=$simTime: simulated time stopped advancing (Issue #1485)",
		cause
	)
