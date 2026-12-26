/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * A run has one idle clock (Issue #1580, ruling of the traffic-simulation-expert, review round 2): an arm of
 * `ExampleRegistry` whose control step is wrapped in [IdleWorkWatchdogStep] (the LLM examples) has no hold clock,
 * and every other arm with a hold port (the rule-based arms, console and GUI, and the `*Sync` examples through
 * `wireSynchronousDispatcher`) has a hold clock on its hold port and no idle-work step (ruling R8 of #1485).
 *
 * Builds each example without running it; no Ollama is needed (adapter construction performs no network I/O).
 */
@DisplayName("One idle clock per arm (Issue #1580)")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class OneIdleClockPerArmTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private enum class Clock { IDLE_WORK_STEP, HOLD_CLOCK }

	private fun clocksOf(
		map: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext>,
		example: String
	): List<Clock> =
		createExampleContextFromMap(map, get<SimulationContextFactory>(), example).use { context ->
			val loop = context.mainProcess as? ShuntingLoop
			assertThat(loop, name = "$example main process").isNotNull()
			val port = loop?.holdEvaluator
			assertThat(port, name = "$example hold port").isNotNull().isInstanceOf(DefaultTrainLifecyclePort::class)
			listOfNotNull(
				Clock.IDLE_WORK_STEP.takeIf { loop?.controlStepListener is IdleWorkWatchdogStep },
				Clock.HOLD_CLOCK.takeIf { (port as? DefaultTrainLifecyclePort)?.holdClock != null }
			)
		}

	@ParameterizedTest(name = "console {0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.SHUNTING_LOOP_SYNC,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_SYNC,
			ExampleNames.PRAHA_HLAVNI_NADRAZI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED
		]
	)
	fun `a rule-based console arm has the hold clock only`(example: String) {
		assertThat(clocksOf(get<ExampleRegistry>().examples, example)).isEqualTo(listOf(Clock.HOLD_CLOCK))
	}

	@ParameterizedTest(name = "GUI {0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.PRAHA_HLAVNI_NADRAZI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED
		]
	)
	fun `a rule-based GUI arm has the hold clock only`(example: String) {
		assertThat(clocksOf(get<ExampleRegistry>().guiExamples, example)).isEqualTo(listOf(Clock.HOLD_CLOCK))
	}

	@ParameterizedTest(name = "console {0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP_AI,
			ExampleNames.CERVENY_UJEZD_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
		]
	)
	fun `an LLM console arm has the idle-work step only`(example: String) {
		assertThat(clocksOf(get<ExampleRegistry>().examples, example)).isEqualTo(listOf(Clock.IDLE_WORK_STEP))
	}

	@ParameterizedTest(name = "GUI {0}")
	@ValueSource(
		strings = [ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI, ExampleNames.PRAHA_HLAVNI_NADRAZI_AI]
	)
	fun `an LLM GUI arm has the idle-work step only`(example: String) {
		assertThat(clocksOf(get<ExampleRegistry>().guiExamples, example)).isEqualTo(listOf(Clock.IDLE_WORK_STEP))
	}
}
