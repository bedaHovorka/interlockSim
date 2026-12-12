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
 * ([DispatcherRunConfig.idleBoundSimSeconds]) through [IdleWorkWatchdog.boundFor], is the running side of the
 * header check of a replay whose recording carries no bound.
 *
 * `longestPlannedDwellSeconds = 0.0` stays until the timetable-driven arrivals leaf of #1447 feeds the dwell into
 * [IdleWorkWatchdog.boundFor]: the Praha peak timetable plans a dwell of up to 1500 s, which the default bound does
 * not cover. `IdleBoundPrahaDwellTripwireTest` fails when the wired traffic changes that.
 */
internal fun effectiveIdleBoundSimSeconds(config: DispatcherRunConfig): Double = withNoDwell(config.idleBoundSimSeconds)

/**
 * The effective idle bound of a live LLM run declared with [profile] (Issue #1587): the profile's idle bound through
 * [IdleWorkWatchdog.boundFor], with the same zero dwell term as above. In a live run the profile is the source of the
 * bound; a replay takes the bound its recording carries.
 */
internal fun effectiveIdleBoundSimSeconds(profile: DispatcherModelProfile): Double =
	withNoDwell(profile.idleBoundSimSeconds)

private fun withNoDwell(idleBoundSimSeconds: Double): Double =
	IdleWorkWatchdog.boundFor(idleBoundSimSeconds, longestPlannedDwellSeconds = 0.0)
