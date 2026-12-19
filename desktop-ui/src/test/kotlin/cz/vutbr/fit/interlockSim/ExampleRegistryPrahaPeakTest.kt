/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.2 (Issue #1590): the Praha peak example pair.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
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
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The Praha peak pair of Issue #1590 (traffic-simulation-expert ruling, decisions 1-3): `prahaHlavniNadraziPeak` and
 * `prahaHlavniNadraziPeakAI` run the peak timetable on the Praha Station variant at its topology capacity, the seed
 * means the normal disturbance of that seed, the AI example is an LLM example with a replay target, and only the
 * rule-based arm is in the GUI map before the #1593 sign-off (R51, owner point O2). Contexts are built, never run.
 */
@DisplayName("ExampleRegistry - Praha peak examples (#1590)")
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class ExampleRegistryPrahaPeakTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun loopOf(ctx: DefaultSimulationContext): ShuntingLoop {
		val loop = ctx.mainProcess
		assertThat(loop).isNotNull().isInstanceOf(ShuntingLoop::class)
		return loop as ShuntingLoop
	}

	private fun recordedArm(ctx: DefaultSimulationContext): DispatcherArm =
		checkNotNull(ctx.scope.getOrNull<DispatcherRunRecorder>()).snapshot().arm

	@Test
	fun `the peak control arm runs the timetable at the topology capacity`() {
		val registry = get<ExampleRegistry>()
		val ctx =
			createExampleContextFromMap(registry.examples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK).tracked()
		val loop = loopOf(ctx)

		assertThat(loop.usesPlannedArrivals, name = "planned arrivals").isTrue()
		assertThat(loop.stationCapacity, name = "admission cap").isEqualTo(loop.topologyCapacity)
		assertThat(recordedArm(ctx), name = "recorded arm").isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(registry.usesLlmDispatcher(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK), name = "LLM").isFalse()
	}

	@Test
	fun `the peak AI example is an LLM example and stays out of the GUI map`() {
		val registry = get<ExampleRegistry>()
		val ctx =
			createExampleContextFromMap(registry.examples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI).tracked()

		assertThat(loopOf(ctx).usesPlannedArrivals, name = "planned arrivals").isTrue()
		assertThat(recordedArm(ctx), name = "recorded arm").isEqualTo(DispatcherArm.LLM_TOOL_CALLING)
		assertThat(registry.usesLlmDispatcher(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI), name = "LLM").isTrue()
		assertThat(registry.guiExamples.keys, name = "GUI examples").doesNotContain(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI)
		assertThat(
			loopOf(
				createExampleContextFromMap(registry.guiExamples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK).tracked()
			).usesPlannedArrivals,
			name = "GUI peak control arm"
		).isTrue()
	}

	@Test
	fun `the seed means the normal disturbance of that seed`() {
		val traffic = prahaPeakTrafficOf(arrayOf("example", ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK, "5400", "7"))

		assertThat(traffic.seed, name = "traffic seed").isEqualTo(7L)
		assertThat(traffic.generatorSeed, name = "random generator seed").isEqualTo(0L)
		assertThat(checkNotNull(traffic.plannedArrivals).draw(), name = "entries of seed 7")
			.isEqualTo(PlannedEntries.of(PrahaPeakTimetable.trains, ArrivalDisturbance.Normal(7L)))
		assertThat(
			prahaPeakTrafficOf(arrayOf("example", ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK, "5400")).seed,
			name = "default"
		).isEqualTo(0L)
	}

	@Test
	fun `the peak AI replay target is the Station variant with the peak traffic of the recorded seed`() {
		val (xmlPath, traffic) =
			checkNotNull(
				get<ExampleRegistry>().replayTargetOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI, 5L)
			)

		assertThat(xmlPath, name = "network").isEqualTo(BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH)
		assertThat(traffic.seed, name = "seed").isEqualTo(5L)
		assertThat(checkNotNull(traffic.plannedArrivals).draw(), name = "entries")
			.isEqualTo(PlannedEntries.of(PrahaPeakTimetable.trains, ArrivalDisturbance.Normal(5L)))
	}

	@Test
	fun `the peak AI replay header records the bound of the longest planned dwell`() {
		// Issue #1587: the live run's bound comes from its declared model profile, plus the planned dwell.
		val ctx =
			createExampleContextFromMap(get<ExampleRegistry>().examples, get(), ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI)
				.tracked()
		val header = checkNotNull(ctx.scope.publishedOrNull<CommandStreamCapture>()) { "no command stream capture" }.header
		val profile = ctx.scope.get<DispatcherModelProfile>()

		assertThat(header.idleBoundSimSeconds, name = "header idle bound")
			.isEqualTo(IdleWorkWatchdog.boundFor(profile.idleBoundSimSeconds, PrahaPeakTimetable.longestPlannedDwellSeconds))
	}
}
