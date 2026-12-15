/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.5 (Issue #1642): the late-and-bunched example pair of the 16-train level.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Level
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The late-and-bunched example pair of the 16-train level (Issue #1642; traffic is identified by the example name in
 * the replay target and the sweep key): `prahaHlavniNadraziLevel16LateBunched` and its AI twin run
 * [LateAndBunched.LEVEL] on the Praha Station variant at its topology capacity, the seed means [LateAndBunched] of that
 * seed, the AI example is an LLM example with a replay target, and only the rule-based arm is in the GUI map (R51).
 * Contexts are built, never run.
 */
@DisplayName("ExampleRegistry - Praha 16-train level late-and-bunched examples (#1642)")
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class ExampleRegistryPrahaLevel16LateBunchedTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun loopOf(ctx: DefaultSimulationContext): ShuntingLoop {
		val loop = ctx.mainProcess
		assertThat(loop).isNotNull().isInstanceOf(ShuntingLoop::class)
		return loop as ShuntingLoop
	}

	private fun recordedArm(ctx: DefaultSimulationContext): DispatcherArm =
		checkNotNull(ctx.scope.getOrNull<DispatcherRunRecorder>()).snapshot().arm

	@Test
	fun `the control arm runs the level at the topology capacity and is in the GUI map`() {
		val registry = get<ExampleRegistry>()
		val name = ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED
		val ctx = createExampleContextFromMap(registry.examples, get(), name).tracked()
		val loop = loopOf(ctx)

		assertThat(loop.usesPlannedArrivals, name = "planned arrivals").isTrue()
		assertThat(loop.stationCapacity, name = "admission cap").isEqualTo(loop.topologyCapacity)
		assertThat(recordedArm(ctx), name = "recorded arm").isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(registry.usesLlmDispatcher(name), name = "LLM").isFalse()
		assertThat(registry.guiExamples.keys, name = "GUI examples").contains(name)
		assertThat(
			loopOf(createExampleContextFromMap(registry.guiExamples, get(), name).tracked()).usesPlannedArrivals,
			name = "GUI control arm"
		).isTrue()
	}

	@Test
	fun `the AI example is an LLM example and stays out of the GUI map`() {
		val registry = get<ExampleRegistry>()
		val name = ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
		val ctx = createExampleContextFromMap(registry.examples, get(), name).tracked()

		assertThat(loopOf(ctx).usesPlannedArrivals, name = "planned arrivals").isTrue()
		assertThat(recordedArm(ctx), name = "recorded arm").isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(registry.usesLlmDispatcher(name), name = "LLM").isTrue()
		assertThat(registry.guiExamples.keys, name = "GUI examples").doesNotContain(name)
	}

	@Test
	fun `the seed means the late-and-bunched range of that seed`() {
		val name = ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED
		val traffic = prahaLevel16LateBunchedTrafficOf(arrayOf("example", name, "7200", "7"))

		assertThat(traffic.seed, name = "traffic seed").isEqualTo(7L)
		assertThat(traffic.generatorSeed, name = "random generator seed").isEqualTo(0L)
		assertThat(checkNotNull(traffic.plannedArrivals).draw(), name = "entries of seed 7")
			.isEqualTo(PlannedEntries.ofLateAndBunched(LateAndBunched(7L)))
		assertThat(traffic.longestPlannedDwellSeconds, name = "longest planned dwell")
			.isEqualTo(Level.LEVEL_16.longestPlannedDwellSeconds)
		assertThat(prahaLevel16LateBunchedTrafficOf(arrayOf("example", name, "7200")).seed, name = "default")
			.isEqualTo(0L)
	}

	@Test
	fun `the AI replay target is the Station variant with the late-and-bunched traffic of the recorded seed`() {
		val (xmlPath, traffic) =
			checkNotNull(
				get<ExampleRegistry>().replayTargetOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI, 5L)
			)

		assertThat(xmlPath, name = "network").isEqualTo(BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH)
		assertThat(traffic.seed, name = "seed").isEqualTo(5L)
		assertThat(checkNotNull(traffic.plannedArrivals).draw(), name = "entries")
			.isEqualTo(PlannedEntries.ofLateAndBunched(LateAndBunched(5L)))
	}

	@Test
	fun `the AI replay header records the bound of the longest planned dwell of the level`() {
		// Issue #1587: the live run's bound comes from its declared model profile, plus the planned dwell.
		val ctx =
			createExampleContextFromMap(
				get<ExampleRegistry>().examples,
				get(),
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
			).tracked()
		val header = checkNotNull(ctx.scope.publishedOrNull<CommandStreamCapture>()) { "no command stream capture" }.header
		val profile = ctx.scope.get<DispatcherModelProfile>()

		assertThat(header.idleBoundSimSeconds, name = "header idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(profile.idleBoundSimSeconds, Level.LEVEL_16.longestPlannedDwellSeconds))
	}
}
