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
import assertk.assertions.isFalse
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.IdleWorkWatchdogStep
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContextFromMap
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * The run watchdog's idle-work trigger (Issue #1485, trigger 2) is armed only where a model dispatches
 * (ruling R8): a rule-based control arm is judged by `ExitPassBars` and the #895 bracket, so its loop's
 * control step is never wrapped in an [IdleWorkWatchdogStep], console or GUI. An LLM example's is.
 *
 * Builds each example without running it; no Ollama is needed (adapter construction performs no network I/O).
 */
@DisplayName("A rule-based arm does not arm the idle-work watchdog (Issue #1485)")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class RuleBasedArmDoesNotArmIdleWatchdogTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun assertNotArmed(
		map: Map<String, (SimulationContextFactory, Array<String>) -> SimulationContext>,
		example: String
	) {
		createExampleContextFromMap(map, get<SimulationContextFactory>(), example).use { context ->
			val listener = (context.mainProcess as? ShuntingLoop)?.controlStepListener
			assertThat(listener is IdleWorkWatchdogStep, name = "$example control step is the idle-work step").isFalse()
		}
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
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
			ExampleNames.MULTI_TRAIN_LOOP,
			ExampleNames.THREE_TRAIN_LOOP
		]
	)
	fun `a rule-based console example does not arm it`(example: String) {
		assertNotArmed(get<ExampleRegistry>().examples, example)
	}

	@ParameterizedTest(name = "GUI {0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.PRAHA_HLAVNI_NADRAZI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
			ExampleNames.MULTI_TRAIN_LOOP,
			ExampleNames.THREE_TRAIN_LOOP
		]
	)
	fun `a rule-based GUI example does not arm it`(example: String) {
		assertNotArmed(get<ExampleRegistry>().guiExamples, example)
	}

	@Test
	fun `the LLM console example arms it`() {
		createExampleContextFromMap(
			get<ExampleRegistry>().examples,
			get<SimulationContextFactory>(),
			ExampleNames.SHUNTING_LOOP_AI
		).use { context ->
			assertThat((context.mainProcess as? ShuntingLoop)?.controlStepListener, name = "shuntingLoopAI control step")
				.isNotNull()
				.isInstanceOf(IdleWorkWatchdogStep::class)
		}
	}
}
