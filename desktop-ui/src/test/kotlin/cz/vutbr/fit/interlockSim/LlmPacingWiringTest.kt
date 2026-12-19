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
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherPacing
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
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
 * Which arms pace (Issue #1618): only the LLM arm, headless and GUI. Its context publishes the [DispatcherPacing], its
 * run recorder carries the pacing figures, and the headless example hands the [PacingSimulationController] to
 * `context.run()`. The rule-based arms and the synchronous twins publish no pacing and keep their own throttle.
 *
 * Contexts are built, never run, so no Ollama call, GUI window or driver thread starts.
 */
@DisplayName("Only the LLM arm paces (Issue #1618)")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class LlmPacingWiringTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = [ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI])
	fun `a headless LLM example runs on the pacing controller with the profile's minimum`(example: String) {
		val ctx = createExampleContextFromMap(get<ExampleRegistry>().examples, get(), example).tracked()

		val pacing = assertThat(ctx.scope.publishedOrNull<DispatcherPacing>()).isNotNull()
		val controller = ctx.scope.publishedOrNull<SimulationController>()
		assertThat(controller).isNotNull().isInstanceOf<PacingSimulationController>()
		assertThat((controller as PacingSimulationController).pacing).isSameInstanceAs(
			ctx.scope.publishedOrNull<DispatcherPacing>()
		)
		pacing.transform { it.minimumSpeed }.isEqualTo(ctx.scope.get<DispatcherModelProfile>().minimumPacedSpeed)
		assertThat(
			ctx.scope
				.get<DispatcherRunRecorder>()
				.snapshot()
				.pacingRateDistribution,
			name = "recorded"
		).isNotNull()
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = [ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI])
	fun `a GUI LLM example publishes its pacing for the runner`(example: String) {
		val ctx = createExampleContextFromMap(get<ExampleRegistry>().guiExamples, get(), example).tracked()

		assertThat(ctx.scope.publishedOrNull<DispatcherPacing>()).isNotNull()
		assertThat(
			ctx.scope
				.get<DispatcherRunRecorder>()
				.snapshot()
				.pacingRateDistribution,
			name = "recorded"
		).isNotNull()
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.SHUNTING_LOOP_SYNC,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_SYNC
		]
	)
	fun `a rule-based arm or a synchronous twin does not pace`(example: String) {
		val ctx = createExampleContextFromMap(get<ExampleRegistry>().examples, get(), example).tracked()

		assertThat(ctx.scope.publishedOrNull<DispatcherPacing>()).isNull()
		assertThat(ctx.scope.publishedOrNull<SimulationController>() is PacingSimulationController).isEqualTo(false)
		ctx.scope.getOrNull<DispatcherRunRecorder>()?.let { recorder ->
			assertThat(recorder.snapshot().pacingRateDistribution, name = "recorded").isNull()
		}
	}
}
