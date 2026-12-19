/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.5 (Issue #1642): the late-and-bunched examples on the 16-train level.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.ExampleRegistry.LoopTraffic
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.sim.PlannedArrivals
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import cz.vutbr.fit.interlockSim.timetable.trainPlanOf

/**
 * The traffic of both late-and-bunched arms (Issue #1642; ruling of 2026-12-13, option B): the 16 trains of
 * [LateAndBunched.LEVEL] under [LateAndBunched] of [seed] ([PlannedEntries.ofLateAndBunched]), at the topology capacity
 * of the Station variant, with the level's longest planned dwell as the term of the idle bound and the static plan of its
 * rows ([trainPlanOf], Issue #1644; planned figures only, never the drawn lateness). [LoopTraffic.seed] is
 * the traffic seed the replay header records. The example name is what identifies this range (in the replay target
 * and the sweep key): the seed alone means the normal range on `prahaHlavniNadraziLevel16`.
 */
internal fun prahaLevel16LateBunchedTraffic(seed: Long): LoopTraffic =
	LoopTraffic(
		maxConcurrentTrains = null,
		seed = seed,
		maxTrains = null,
		plannedArrivals = PlannedArrivals { PlannedEntries.ofLateAndBunched(LateAndBunched(seed)) },
		longestPlannedDwellSeconds = LateAndBunched.LEVEL.longestPlannedDwellSeconds,
		trainPlan = trainPlanOf(LateAndBunched.LEVEL.trains),
		identityOverride = TrafficIdentity.lateAndBunched(LateAndBunched(seed)),
		trainLengthMetres = PrahaPeakTimetable.TRAIN_LENGTH
	)

/** The late-and-bunched traffic of the command line [args]: the seed `args[3]` (default 0). */
internal fun prahaLevel16LateBunchedTrafficOf(args: Array<String>): LoopTraffic =
	prahaLevel16LateBunchedTraffic(args.getOrNull(3)?.toLong() ?: 0L)

/**
 * The rule-based control arm of the late-and-bunched range for console mode (Issue #1642): the `prahaHlavniNadrazi`
 * wiring with the traffic of [prahaLevel16LateBunchedTrafficOf]. Reported, never an exit gate (R45).
 */
internal fun ExampleRegistry.createPrahaLevel16LateBunchedExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	ruleBasedAgentShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaLevel16LateBunchedTrafficOf(args)
	)

/**
 * The LLM arm of the late-and-bunched range for console mode (Issue #1642): the `prahaHlavniNadraziAI` wiring with the
 * traffic of its control twin. R51: no live model drives it before the #1593 sign-off.
 */
internal fun ExampleRegistry.createPrahaLevel16LateBunchedAIExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	llmShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaLevel16LateBunchedTrafficOf(args)
	)

/** The rule-based late-and-bunched arm for the animated GUI (Issue #1642), with [prahaLevel16LateBunchedTrafficOf]. */
internal fun ExampleRegistry.createPrahaLevel16LateBunchedGuiExample(
	factory: SimulationContextFactory,
	args: Array<String>
): SimulationContext =
	guiShuntingLoopExample(
		factory,
		args,
		BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
		prahaLevel16LateBunchedTrafficOf(args)
	)
