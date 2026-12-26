/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.HostRunEnd
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.exceptions.runFailureOf

/**
 * How a run that `SimulationContext.run()` ended with a throw is recorded (Issue #1112): the end cause of its
 * run JSON and the process failure, if one ended it. Shared by the headless `Main.runAndReport` and the GUI's
 * STOPPED transition, so both record a failed run the same way.
 *
 * @property cause The end cause the run JSON records.
 * @property processFailure The process failure that ended the run; `null` when none did.
 */
internal class RunFailureEnd(
	val cause: RunEndCause,
	val processFailure: ProcessFailure?
) {
	companion object {
		/**
		 * The run failure [thrown] stands for (Issue #1112), for the headless and the GUI path alike: the
		 * shared lookup [runFailureOf] of `:core`, which also finds a failure a run-end cancellation carries as
		 * suppressed.
		 */
		fun failureOf(thrown: Throwable): SimulationException? = runFailureOf(thrown)

		/**
		 * The end of a run that threw [failure]: [RunEndCause.PROCESS_FAILED] with its record for a
		 * [ProcessFailedException], [RunEndCause.ENGINE_RETRY_BOUND] for an [EngineRetryBoundException],
		 * [RunEndCause.ENGINE_STALLED], [RunEndCause.DISPATCHER_IDLE] or [RunEndCause.DISPATCHER_FAILURE_BOUND] for a
		 * [WatchdogStopException] of that cause (Issues #1485, #1585), [RunEndCause.TERMINATED_EARLY] for bare
		 * process control (`null`) or anything else.
		 */
		fun of(failure: Throwable?): RunFailureEnd =
			when (failure) {
				is ProcessFailedException -> RunFailureEnd(RunEndCause.PROCESS_FAILED, failure.processFailure)
				is EngineRetryBoundException -> RunFailureEnd(RunEndCause.ENGINE_RETRY_BOUND, null)
				is WatchdogStopException -> RunFailureEnd(watchdogEndCause(failure.stopCause), null)
				else -> RunFailureEnd(RunEndCause.TERMINATED_EARLY, null)
			}

		/** The run end cause of the run watchdog's [cause] (Issue #1485). */
		private fun watchdogEndCause(cause: WatchdogStopCause): RunEndCause =
			when (cause) {
				WatchdogStopCause.ENGINE_STALLED -> RunEndCause.ENGINE_STALLED
				WatchdogStopCause.DISPATCHER_IDLE -> RunEndCause.DISPATCHER_IDLE
				WatchdogStopCause.DISPATCHER_FAILURE_BOUND -> RunEndCause.DISPATCHER_FAILURE_BOUND
			}

		/**
		 * The end cause of a GUI run from its one recorded end ([HostRunEnd], Issue #1586, closing #1549): the failure
		 * that ended it ([of]) when there is one, [RunEndCause.MANUAL_STOP] for a run the user stopped first, else
		 * [RunEndCause.NATURAL_COMPLETION] (also when no writer recorded an end). Before Issue #1112 a GUI run a
		 * process failure ended read as a natural completion, because the simulation thread swallowed the failure.
		 */
		fun guiRunEndCause(end: HostRunEnd?): RunEndCause {
			val failure = end?.failure
			return when {
				failure != null -> of(failure).cause
				end?.stoppedByUser == true -> RunEndCause.MANUAL_STOP
				else -> RunEndCause.NATURAL_COMPLETION
			}
		}
	}
}
