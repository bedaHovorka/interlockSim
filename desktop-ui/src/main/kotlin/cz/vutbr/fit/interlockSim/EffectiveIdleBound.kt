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

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog

/**
 * The effective idle bound of an LLM example's run under [config] (Issue #1485, ruling R8; Issue #1575): the bound
 * the run watchdog's idle-work trigger is armed with, and the one its replay header records. Since Issue #1587 a
 * live LLM run takes it from its model profile (the overload below); this one, from the dispatcher configuration
 * ([DispatcherRunConfig.idleBoundSimSeconds]) and the traffic's [longestPlannedDwellSeconds] through
 * [IdleWorkWatchdog.boundFor], is the running side of the header check of a replay whose recording carries no bound.
 *
 * Since Issue #1590 the Praha peak examples pass the longest planned dwell of the peak timetable (1500 s), so a correct
 * give-way behind a dwelling train never fails the run; every other example plans no dwell (`0.0`) and keeps its
 * configured bound. `IdleBoundPrahaDwellTripwireTest` pins both.
 */
internal fun effectiveIdleBoundSimSeconds(
	config: DispatcherRunConfig,
	longestPlannedDwellSeconds: Double = 0.0
): Double = IdleWorkWatchdog.boundFor(config.idleBoundSimSeconds, longestPlannedDwellSeconds)

/**
 * The effective idle bound of a live LLM run declared with [profile] (Issue #1587): the profile's idle bound and the
 * traffic's [longestPlannedDwellSeconds] through [IdleWorkWatchdog.boundFor], with the same dwell term as above. In a
 * live run the profile is the source of the bound; a replay takes the bound its recording carries.
 */
internal fun effectiveIdleBoundSimSeconds(
	profile: DispatcherModelProfile,
	longestPlannedDwellSeconds: Double = 0.0
): Double = IdleWorkWatchdog.boundFor(profile.idleBoundSimSeconds, longestPlannedDwellSeconds)
