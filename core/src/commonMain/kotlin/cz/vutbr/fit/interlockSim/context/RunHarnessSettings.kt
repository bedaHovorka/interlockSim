/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.util.monotonicNanosKMP

/**
 * The process-level decisions a run of [DefaultSimulationContext] takes from its owner (Issue #1485): one
 * documented seam, which [DefaultSimulationContext.run] reads once at its start and keeps for the whole run.
 *
 * It replaces the former test seam `DefaultSimulationContext.integrationRetryLimit` (a review minor of
 * PR #1538). It also carries the process-level decisions of the engine-liveness watchdog (#1485 trigger 1,
 * ruling R5): its settings, its clock and ticker, and what happens when a cancelled run does not return within the
 * grace period. Only a process owner (JVM `Main`, `:fast-sim`) installs an [exitAction]; the GUI and in-process
 * tests keep `null`, so a run that spins is abandoned, never the process.
 *
 * @property integrationRetryLimit The kernel's integration retry bound for the run (`Simulation.integrationRetryLimit`,
 *   kDisco#85); `null` keeps the kDisco default, as production does. A test sets a small bound to reach it
 *   without depending on the default.
 * @property watchdog The settings of the engine-liveness trigger.
 * @property clock The wall clock the guard reads, in nanoseconds; tests inject a fake one.
 * @property ticker Waits for the guard's next check; `null` waits [WatchdogSettings.checkIntervalSeconds]. Tests
 *   inject a manual one.
 * @property engineStallSink Writes the minimal run JSON when a cancelled run did not return within the grace
 *   period; called on the guard's thread, right before [exitAction].
 * @property exitAction Ends the process with the given code (`ENGINE_STALLED_EXIT_CODE`) after
 *   [engineStallSink]; `null` (the default) abandons the spinning thread instead.
 * @since Issue #1485 (Goal 9B SP5.12)
 */
data class RunHarnessSettings(
	val integrationRetryLimit: Int? = null,
	val watchdog: WatchdogSettings = WatchdogSettings.DEFAULT,
	val clock: () -> Long = ::monotonicNanosKMP,
	val ticker: (suspend () -> Unit)? = null,
	val engineStallSink: (EngineStallReport) -> Unit = {},
	val exitAction: ((Int) -> Unit)? = null
) {
	companion object {
		/**
		 * The settings of a run whose owner declares none: the kDisco defaults, the committed watchdog values, no
		 * minimal run JSON and no process exit.
		 */
		val DEFAULT: RunHarnessSettings = RunHarnessSettings()
	}
}
