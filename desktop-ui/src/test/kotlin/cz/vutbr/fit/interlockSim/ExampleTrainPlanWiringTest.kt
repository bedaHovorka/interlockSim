/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.6 (Issue #1644): the static train plan each example installs at wiring.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.ports.TrainPlan
import cz.vutbr.fit.interlockSim.ports.TrainPlanHolder
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.LateAndBunched
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable.Level
import cz.vutbr.fit.interlockSim.timetable.trainPlanOf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The plan each example installs at wiring (Issue #1644): every example of the #1489 timetable (the peak pair of #1590,
 * the level-16 pair of #1643 and the late-and-bunched pair of #1642, console and GUI) holds the plan of its rows, every
 * other example the empty plan, and a context installs one plan only. Contexts are built, never run;
 * `TrainPlanKeyMappingTest` runs them.
 */
@DisplayName("Example wiring - the static train plan (#1644)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ExampleTrainPlanWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun consolePlanOf(name: String): TrainPlan = holderOf(consoleContextOf(name)).plan

	private fun consoleContextOf(name: String): DefaultSimulationContext =
		createExampleContextFromMap(get<ExampleRegistry>().examples, get(), name).tracked()

	private fun holderOf(context: DefaultSimulationContext): TrainPlanHolder = context.scope.get()

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = [ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK, ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI])
	fun `the peak examples hold the plan of the 24 trains`(name: String) {
		assertThat(consolePlanOf(name), name = name).isEqualTo(trainPlanOf(PrahaPeakTimetable.trains))
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = [ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16, ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI])
	fun `the level-16 examples hold the plan of the 16 rows`(name: String) {
		val plan = consolePlanOf(name)

		assertThat(plan, name = name).isEqualTo(trainPlanOf(Level.LEVEL_16.trains))
		assertThat(plan.trains.size, name = "$name: rows").isEqualTo(16)
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
		]
	)
	fun `the late-and-bunched examples hold the plan of the level rows`(name: String) {
		assertThat(consolePlanOf(name), name = name).isEqualTo(trainPlanOf(LateAndBunched.LEVEL.trains))
	}

	@Test
	fun `the GUI control arms of the timetable hold the same plans`() {
		val registry = get<ExampleRegistry>()
		val expected =
			mapOf(
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK to trainPlanOf(PrahaPeakTimetable.trains),
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16 to trainPlanOf(Level.LEVEL_16.trains),
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED to trainPlanOf(LateAndBunched.LEVEL.trains)
			)

		expected.forEach { (name, plan) ->
			val context = createExampleContextFromMap(registry.guiExamples, get(), name).tracked()
			assertThat(holderOf(context).plan, name = "GUI $name").isEqualTo(plan)
		}
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.SHUNTING_LOOP_AI,
			ExampleNames.SHUNTING_LOOP_SYNC,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI
		]
	)
	fun `every other example holds the empty plan`(name: String) {
		assertThat(consolePlanOf(name), name = name).isSameInstanceAs(TrainPlan.EMPTY)
	}

	@Test
	fun `a context installs its plan once`() {
		val context = consoleContextOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16)
		val holder = holderOf(context)
		val installed = holder.plan

		assertThrows<IllegalStateException> { holder.install(TrainPlan.EMPTY) { null } }
		assertThat(holder.plan, name = "plan after a refused second install").isSameInstanceAs(installed)
	}
}
