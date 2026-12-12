/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.2 (Issue #1590): the Praha peak examples.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.ExampleRegistry.LoopTraffic
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable

/**
 * The traffic of both Praha peak arms (Issue #1590; traffic-simulation-expert ruling, decisions 1 and 2): the 24
 * trains of [PrahaPeakTimetable] under [disturbance], at the topology capacity of the Station variant (9), with the
 * longest planned dwell as the term of the idle bound. [LoopTraffic.seed] is the traffic seed the replay header
 * records; the random generator does not run.
 *
 * The CLI and GUI seed (`args[3]`, default 0) always means [ArrivalDisturbance.Normal] of that seed
 * ([prahaPeakTrafficOf]); no seed selects [ArrivalDisturbance.None], which only a caller of this function chooses
 * (tests, the #1591 golden).
 */
internal fun prahaPeakTraffic(
	seed: Long,
	disturbance: ArrivalDisturbance
): LoopTraffic =
	LoopTraffic(
		maxConcurrentTrains = null,
		seed = seed,
		maxTrains = null,
		plannedArrivals = PlannedArrivals { PlannedEntries.of(PrahaPeakTimetable.trains, disturbance) },
		longestPlannedDwellSeconds = PrahaPeakTimetable.longestPlannedDwellSeconds
	)

/** The peak traffic of the command line [args]: the normal disturbance of the seed `args[3]` (default 0). */
internal fun prahaPeakTrafficOf(args: Array<String>): LoopTraffic {
	val seed = args.getOrNull(3)?.toLong() ?: 0L
	return prahaPeakTraffic(seed, ArrivalDisturbance.Normal(seed))
}

/**
 * The Praha peak rule-based control arm for console mode (Issue #1590): the `prahaHlavniNadrazi` wiring with the
 * peak traffic of [prahaPeakTrafficOf].
 */
internal fun ExampleRegistry.createPrahaPeakExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	ruleBasedAgentShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaPeakTrafficOf(args)
	)

/**
 * The Praha peak LLM arm for console mode (Issue #1590): the `prahaHlavniNadraziAI` wiring with the peak traffic of
 * its control twin. R51: no live model drives it before the #1593 sign-off.
 */
internal fun ExampleRegistry.createPrahaPeakAIExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	llmShuntingLoopExample(factory, args, BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH, prahaPeakTrafficOf(args))

/** The Praha peak rule-based arm for the animated GUI (Issue #1590), with the peak traffic of [prahaPeakTrafficOf]. */
internal fun ExampleRegistry.createPrahaPeakGuiExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	guiShuntingLoopExample(factory, args, BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH, prahaPeakTrafficOf(args))
