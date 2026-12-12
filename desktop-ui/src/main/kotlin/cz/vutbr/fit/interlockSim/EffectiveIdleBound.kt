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

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog

/**
 * The effective idle bound of an LLM example's run under [config] (Issue #1485, ruling R8; Issue #1575): the bound
 * the run watchdog's idle-work trigger is armed with, and the one its replay header records. It comes from the
 * dispatcher configuration ([DispatcherRunConfig.idleBoundSimSeconds]) through [IdleWorkWatchdog.boundFor].
 *
 * `longestPlannedDwellSeconds = 0.0` stays until the timetable-driven arrivals leaf of #1447 feeds the dwell into
 * [IdleWorkWatchdog.boundFor]: the Praha peak timetable plans a dwell of up to 1500 s, which the default bound does
 * not cover. `IdleBoundPrahaDwellTripwireTest` fails when the wired traffic changes that.
 */
internal fun effectiveIdleBoundSimSeconds(config: DispatcherRunConfig): Double =
	IdleWorkWatchdog.boundFor(config.idleBoundSimSeconds, longestPlannedDwellSeconds = 0.0)
