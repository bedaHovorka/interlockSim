/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.4 (Issue #1643): the example pair of the 16-train level.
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
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PlannedEntries
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Level
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The example pair of the 16-train level (Issue #1643; traffic-simulation-expert ruling: a separate pair, because
 * traffic is identified by the example name in `ExitPassBars`, the replay target and the sweep key):
 * `prahaHlavniNadraziLevel16` and `prahaHlavniNadraziLevel16AI` run [Level.LEVEL_16] on the Praha Station variant at
 * its topology capacity, the seed means the normal disturbance of that seed drawn as for the peak, the AI example is
 * an LLM example with a replay target, and only the rule-based arm is in the GUI map before the #1593 sign-off (R51).
 * Contexts are built, never run.
 */
@DisplayName("ExampleRegistry - Praha 16-train level examples (#1643)")
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class ExampleRegistryPrahaLevel16Test : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun loopOf(ctx: DefaultSimulationContext): ShuntingLoop {
		val loop = ctx.mainProcess
		assertThat(loop).isNotNull().isInstanceOf(ShuntingLoop::class)
		return loop as ShuntingLoop
	}

	private fun recordedArm(ctx: DefaultSimulationContext): DispatcherArm =
		checkNotNull(ctx.scope.getOrNull<DispatcherRunRecorder>()).snapshot().arm

	@Test
	fun `the level-16 control arm runs the level at the topology capacity and is in the GUI map`() {
		val registry = get<ExampleRegistry>()
		val ctx =
			createExampleContextFromMap(registry.examples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16).tracked()
		val loop = loopOf(ctx)

		assertThat(loop.usesPlannedArrivals, name = "planned arrivals").isTrue()
		assertThat(loop.stationCapacity, name = "admission cap").isEqualTo(loop.topologyCapacity)
		assertThat(recordedArm(ctx), name = "recorded arm").isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(registry.usesLlmDispatcher(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16), name = "LLM").isFalse()
		assertThat(registry.guiExamples.keys, name = "GUI examples").contains(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16)
		assertThat(
			loopOf(
				createExampleContextFromMap(registry.guiExamples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16)
					.tracked()
			).usesPlannedArrivals,
			name = "GUI level-16 control arm"
		).isTrue()
	}

	@Test
	fun `the level-16 AI example is an LLM example and stays out of the GUI map`() {
		val registry = get<ExampleRegistry>()
		val ctx =
			createExampleContextFromMap(registry.examples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI).tracked()

		assertThat(loopOf(ctx).usesPlannedArrivals, name = "planned arrivals").isTrue()
		assertThat(recordedArm(ctx), name = "recorded arm").isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(registry.usesLlmDispatcher(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI), name = "LLM").isTrue()
		assertThat(registry.guiExamples.keys, name = "GUI examples")
			.doesNotContain(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI)
	}

	@Test
	fun `the seed means the normal disturbance of that seed on the level`() {
		val traffic = prahaLevel16TrafficOf(arrayOf("example", ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16, "5400", "7"))

		assertThat(traffic.seed, name = "traffic seed").isEqualTo(7L)
		assertThat(traffic.generatorSeed, name = "random generator seed").isEqualTo(0L)
		assertThat(checkNotNull(traffic.plannedArrivals).draw(), name = "entries of seed 7")
			.isEqualTo(PlannedEntries.ofLevel(Level.LEVEL_16, ArrivalDisturbance.Normal(7L)))
		assertThat(traffic.longestPlannedDwellSeconds, name = "longest planned dwell")
			.isEqualTo(Level.LEVEL_16.longestPlannedDwellSeconds)
		assertThat(
			prahaLevel16TrafficOf(arrayOf("example", ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16, "5400")).seed,
			name = "default"
		).isEqualTo(0L)
	}

	@Test
	fun `the level-16 AI replay target is the Station variant with the level traffic of the recorded seed`() {
		val (xmlPath, traffic) =
			checkNotNull(get<ExampleRegistry>().replayTargetOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI, 5L))

		assertThat(xmlPath, name = "network").isEqualTo(BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH)
		assertThat(traffic.seed, name = "seed").isEqualTo(5L)
		assertThat(checkNotNull(traffic.plannedArrivals).draw(), name = "entries")
			.isEqualTo(PlannedEntries.ofLevel(Level.LEVEL_16, ArrivalDisturbance.Normal(5L)))
	}

	@Test
	fun `the level-16 AI replay header records the bound of the longest planned dwell of the level`() {
		// Issue #1587: the live run's bound comes from its declared model profile, plus the planned dwell.
		val ctx =
			createExampleContextFromMap(get<ExampleRegistry>().examples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI)
				.tracked()
		val header = checkNotNull(ctx.scope.publishedOrNull<CommandStreamCapture>()) { "no command stream capture" }.header
		val profile = ctx.scope.get<DispatcherModelProfile>()

		assertThat(header.idleBoundSimSeconds, name = "header idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(profile.idleBoundSimSeconds, Level.LEVEL_16.longestPlannedDwellSeconds))
	}
}
