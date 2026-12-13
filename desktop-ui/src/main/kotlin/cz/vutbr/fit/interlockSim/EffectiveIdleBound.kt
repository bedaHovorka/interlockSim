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
 * dispatcher configuration ([DispatcherRunConfig.idleBoundSimSeconds]) and the traffic's [longestPlannedDwellSeconds]
 * through [IdleWorkWatchdog.boundFor].
 *
 * Since Issue #1590 the Praha peak examples pass the longest planned dwell of the peak timetable (1500 s), so a correct
 * give-way behind a dwelling train never fails the run; every other example plans no dwell (`0.0`) and keeps its
 * configured bound. `IdleBoundPrahaDwellTripwireTest` pins both.
 */
internal fun effectiveIdleBoundSimSeconds(
	config: DispatcherRunConfig,
	longestPlannedDwellSeconds: Double = 0.0
): Double = IdleWorkWatchdog.boundFor(config.idleBoundSimSeconds, longestPlannedDwellSeconds)
