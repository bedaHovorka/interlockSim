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

import kotlinx.serialization.Serializable

/**
 * What the run record keeps of the process failure that ended a run (Issue #1112): the process, the
 * exception and the model time. No qualified class name and no stack trace, so a JVM and a native run
 * of the same failure record the same values (`CrossPlatformParityTest`).
 *
 * @property processName The failed process's own `toString()` when it has one (a train's name, a fault
 *   fixture's description); its simple class name when it only has the identity `toString()` of `Any`,
 *   which differs per run and per platform; `unknown` for an anonymous process with that `toString()`.
 * @property exceptionType The simple class name of the exception that ended the process.
 * @property message The message of that exception; `null` when it has none.
 * @property time The model time of the failure: always a model time, because the failure is built only inside a
 *   run, in the failing process's turn.
 * @since Issue #1112
 */
@Serializable
data class ProcessFailure(
	val processName: String,
	val exceptionType: String,
	val message: String?,
	val time: Double
)

/**
 * A simulation process died of [cause], so the simulation context stopped the run at the model time of the
 * failure (Issue #1112). Before, kDisco handed such a failure to the thread's uncaught-exception handler and
 * the run went on without the process, which still held its blocks.
 *
 * Built while the run is still active, inside the failing process's turn, so its [time] is the model time of
 * the failure; a caller observes it as the exception `SimulationContext.run()` throws after the run end has
 * been delivered, so the run record exists. [MainProcessFailedException] is the case of the main process.
 *
 * @param cause The failure that ended the process.
 * @param process The process that died.
 * @param message The exception message.
 * @since Issue #1112
 */
open class ProcessFailedException(
	cause: Throwable,
	process: Any?,
	message: String = "Simulation process ${processNameOf(process)} failed, so the run ended (Issue #1112)"
) : SimulationException(Severity.FATAL, message, cause, process) {
	/** The record of this failure, as the run JSON persists it. */
	val processFailure: ProcessFailure =
		ProcessFailure(processNameOf(process), cause::class.simpleName ?: UNKNOWN, cause.message, time)

	companion object {
		/**
		 * The name of [process] in a [ProcessFailure]: its own `toString()`, or its simple class name when that
		 * is the identity `toString()` of `Any` (`<class>@<hash in hex>` on the JVM and on Kotlin/Native).
		 */
		fun processNameOf(process: Any?): String {
			if (process == null) return UNKNOWN
			// A process whose own toString() throws must not turn the failure handler into a second failure.
			val text = runCatching { process.toString() }.getOrNull()
			val identitySuffix = "@" + process.hashCode().toUInt().toString(HEX_RADIX)
			return if (text == null || text.endsWith(identitySuffix)) process::class.simpleName ?: UNKNOWN else text
		}

		private const val HEX_RADIX = 16

		/** The name of no process, or of an anonymous one with the identity `toString()`. */
		private const val UNKNOWN = "unknown"
	}
}

/**
 * The run failure [thrown] stands for (Issue #1112): [thrown] itself when it is a [ProcessFailedException], an
 * [EngineRetryBoundException] or a [WatchdogStopException] (Issue #1485), else the first such throwable among its
 * suppressed ones -- a run-end listener's
 * process control carries the run's failure there (`DefaultSimulationContext.endRun`, Issue #1324) -- else
 * `null`. The one lookup of every caller that records a failed run (desktop-ui headless and GUI, fast-sim).
 */
fun runFailureOf(thrown: Throwable): SimulationException? =
	asRunFailure(thrown) ?: thrown.suppressedExceptions.firstNotNullOfOrNull { asRunFailure(it) }

private fun asRunFailure(t: Throwable): SimulationException? =
	when (t) {
		is ProcessFailedException -> t
		is EngineRetryBoundException -> t
		is WatchdogStopException -> t
		else -> null
	}

/**
 * The kernel gave up: kDisco's continuous integration restarted more often in a row than
 * `Simulation.integrationRetryLimit` allows (Issue #1112, kDisco#85), so `Simulation.run` threw
 * `IntegrationRetryLimitException`. That is not a process failure -- no process threw -- and it is not a
 * crash either: the run ran, and its run end was delivered, so the run record exists.
 *
 * @param cause The kernel's `IntegrationRetryLimitException`.
 * @since Issue #1112
 */
class EngineRetryBoundException(
	cause: Throwable
) : SimulationException(
		Severity.FATAL,
		"The kernel reached its integration retry bound, so the run ended (Issue #1112)",
		cause,
		null
	)
