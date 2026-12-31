/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.sim.metrics.performanceLine

/**
 * The run record of [env] as the CLI prints it: `RunRecord.summaryLine`, or a line saying the record
 * is not available while the run has not ended.
 *
 * @since Issue #676 (Goal 6 SP5)
 */
internal fun runRecordLine(env: SimulationEnvironment): String =
	env
		.getMetricsServices()
		.getRunRecordSource()
		.runRecord()
		?.summaryLine()
		?: "Run record: not available, the run has not ended"

/**
 * The performance row of [env]'s run record as the CLI prints it: `RunRecord.performanceLine` (wall
 * and simulated time, real-time ratio, peak admitted trains, route-search budget stops, `reservePath`
 * calls), or a line saying it is not available while the run has not ended.
 *
 * @since Issue #1306 (Goal 6 SP8)
 */
internal fun runPerformanceLine(env: SimulationEnvironment): String =
	env
		.getMetricsServices()
		.getRunRecordSource()
		.runRecord()
		?.performanceLine()
		?: "Performance: not available, the run has not ended"
