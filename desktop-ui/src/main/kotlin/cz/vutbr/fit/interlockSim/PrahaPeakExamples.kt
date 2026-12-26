/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.2 (Issue #1590): the Praha peak examples; SP13.4 (Issue #1643): the 16-train level examples.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.ExampleRegistry.LoopTraffic
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import cz.vutbr.fit.interlockSim.timetable.trainPlanOf

/**
 * The traffic of both Praha peak arms (Issue #1590; traffic-simulation-expert ruling, decisions 1 and 2): the 24
 * trains of [PrahaPeakTimetable] under [disturbance], at the topology capacity of the Station variant (9), with the
 * longest planned dwell as the term of the idle bound and the static plan of the 24 trains ([trainPlanOf], Issue #1644).
 * [LoopTraffic.seed] is the traffic seed the replay header records; the random generator does not run.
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
		longestPlannedDwellSeconds = PrahaPeakTimetable.longestPlannedDwellSeconds,
		trainPlan = trainPlanOf(PrahaPeakTimetable.trains),
		identityOverride = TrafficIdentity.timetable(seed, PrahaPeakTimetable.Level.PEAK, disturbance),
		trainLengthMetres = PrahaPeakTimetable.TRAIN_LENGTH
	)

/**
 * The traffic of both arms of the 16-train level (Issue #1643; R46, and R12 since the owner decision of 2026-12-12):
 * the trains of [PrahaPeakTimetable.Level.LEVEL_16] under [disturbance], drawn as for the peak
 * ([PlannedEntries.ofLevel]: the draws of all 24 trains, the other 8 dropped, then the spacing), at the topology
 * capacity of the Station variant, with the level's longest planned dwell as the term of the idle bound and the static
 * plan of the level's rows ([trainPlanOf], Issue #1644). As for
 * [prahaPeakTraffic], [LoopTraffic.seed] is the traffic seed the replay header records.
 */
internal fun prahaLevel16Traffic(
	seed: Long,
	disturbance: ArrivalDisturbance
): LoopTraffic {
	val level = PrahaPeakTimetable.Level.LEVEL_16
	return LoopTraffic(
		maxConcurrentTrains = null,
		seed = seed,
		maxTrains = null,
		plannedArrivals = PlannedArrivals { PlannedEntries.ofLevel(level, disturbance) },
		longestPlannedDwellSeconds = level.longestPlannedDwellSeconds,
		trainPlan = trainPlanOf(level.trains),
		identityOverride = TrafficIdentity.timetable(seed, level, disturbance),
		trainLengthMetres = PrahaPeakTimetable.TRAIN_LENGTH
	)
}

/** The level-16 traffic of the command line [args]: the normal disturbance of the seed `args[3]` (default 0). */
internal fun prahaLevel16TrafficOf(args: Array<String>): LoopTraffic {
	val seed = args.getOrNull(3)?.toLong() ?: 0L
	return prahaLevel16Traffic(seed, ArrivalDisturbance.Normal(seed))
}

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

/**
 * The rule-based control arm of the 16-train level for console mode (Issue #1643): the `prahaHlavniNadrazi` wiring
 * with the traffic of [prahaLevel16TrafficOf].
 */
internal fun ExampleRegistry.createPrahaLevel16Example(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	ruleBasedAgentShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaLevel16TrafficOf(args)
	)

/**
 * The LLM arm of the 16-train level for console mode (Issue #1643): the `prahaHlavniNadraziAI` wiring with the
 * traffic of its control twin. R51: no live model drives it before the #1593 sign-off.
 */
internal fun ExampleRegistry.createPrahaLevel16AIExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	llmShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaLevel16TrafficOf(args)
	)

/** The rule-based arm of the 16-train level for the animated GUI (Issue #1643), with [prahaLevel16TrafficOf]. */
internal fun ExampleRegistry.createPrahaLevel16GuiExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	guiShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaLevel16TrafficOf(args)
	)
