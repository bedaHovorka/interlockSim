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

/**
 * The process-level decisions a run of [DefaultSimulationContext] takes from its owner (Issue #1485): one
 * documented seam, which [DefaultSimulationContext.run] reads once at its start and keeps for the whole run.
 *
 * It replaces the former test seam `DefaultSimulationContext.integrationRetryLimit` (a review minor of
 * PR #1538). The engine-liveness watchdog of #1485 PR B adds its settings here.
 *
 * @property integrationRetryLimit The kernel's integration retry bound for the run (`Simulation.integrationRetryLimit`,
 *   kDisco#85); `null` keeps the kDisco default, as production does. A test sets a small bound to reach it
 *   without depending on the default.
 * @since Issue #1485 (Goal 9B SP5.12)
 */
data class RunHarnessSettings(
	val integrationRetryLimit: Int? = null
) {
	companion object {
		/** The settings of a run whose owner declares none: the kDisco defaults. */
		val DEFAULT: RunHarnessSettings = RunHarnessSettings()
	}
}
