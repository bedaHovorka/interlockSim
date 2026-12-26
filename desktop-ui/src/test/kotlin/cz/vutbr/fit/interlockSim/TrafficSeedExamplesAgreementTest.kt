/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.dispatcher.routing.CommandStreamCapture
import cz.vutbr.fit.interlockSim.dispatcher.sweep.TRAFFIC_SEED_EXAMPLES
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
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
 * The `aiSweep` traffic-seed axis (Issue #1636) refuses an example outside [TRAFFIC_SEED_EXAMPLES] before the first
 * run, so that set must name exactly the registered examples that read a traffic seed as their fourth argument. An
 * example reads it when an unparseable fourth argument fails its build; one that takes none ignores it. Checked for
 * the console and the GUI examples; each build gets a fresh Koin, as each sweep child gets its own JVM.
 */
@DisplayName("#1636 — TRAFFIC_SEED_EXAMPLES agrees with the examples that read a traffic seed")
class TrafficSeedExamplesAgreementTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun readsSeed(
		factory: (SimulationContextFactory, Array<String>) -> SimulationContext,
		name: String
	): Boolean {
		val built = runCatching { factory(get(), arrayOf("example", name, "60", "not-a-seed")) }
		built.getOrNull()?.let { (it as DefaultSimulationContext).close() }
		return built.exceptionOrNull()?.let { failure ->
			generateSequence(failure) { it.cause }.any { it is NumberFormatException }
		} ?: false
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.SHUNTING_LOOP_AI,
			ExampleNames.SHUNTING_LOOP_SYNC,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_AI,
			ExampleNames.CERVENY_UJEZD_SYNC,
			ExampleNames.PRAHA_HLAVNI_NADRAZI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI,
			ExampleNames.MULTI_TRAIN_LOOP,
			ExampleNames.THREE_TRAIN_LOOP
		]
	)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("a console example reads a traffic seed exactly when the set names it")
	fun consoleExampleAgrees(name: String) {
		val factory = checkNotNull(get<ExampleRegistry>().examples[name])

		assertThat(readsSeed(factory, name), name).isEqualTo(name in TRAFFIC_SEED_EXAMPLES)
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP,
			ExampleNames.SHUNTING_LOOP_AI,
			ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
			ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
			ExampleNames.MULTI_TRAIN_LOOP,
			ExampleNames.THREE_TRAIN_LOOP
		]
	)
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@DisplayName("a GUI example reads a traffic seed exactly when the set names it")
	fun guiExampleAgrees(name: String) {
		val factory = checkNotNull(get<ExampleRegistry>().guiExamples[name])

		assertThat(readsSeed(factory, name), name).isEqualTo(name in TRAFFIC_SEED_EXAMPLES)
	}

	@Test
	@DisplayName("every registered console and GUI example is checked above")
	fun everyExampleIsListed() {
		val registry = get<ExampleRegistry>()
		assertThat(registry.examples.keys + registry.guiExamples.keys).isEqualTo(CHECKED)
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = [ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI])
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	@DisplayName("the fourth example argument is the replay header seed of an LLM example")
	fun seedReachesTheReplayHeader(name: String) {
		val factory = checkNotNull(get<ExampleRegistry>().examples[name])
		val context = factory(get(), arrayOf("example", name, "60", "7")) as DefaultSimulationContext

		context.use {
			val capture = it.scope.publishedOrNull<CommandStreamCapture>()
			assertThat(capture, "command stream capture").isNotNull()
			assertThat(checkNotNull(capture).header.seed, name).isEqualTo(7L)
		}
	}

	@Test
	@DisplayName("the rule-based and the LLM arm read the same traffic for the same seed")
	fun armsArePaired() {
		val args = arrayOf("example", ExampleNames.SHUNTING_LOOP, "600", "7")

		assertThat(loopTrafficOf(args)).isEqualTo(ExampleRegistry.LoopTraffic.DEFAULT.copy(seed = 7L))
		assertThat(loopTrafficOf(arrayOf("example", ExampleNames.SHUNTING_LOOP, "600")))
			.isEqualTo(ExampleRegistry.LoopTraffic.DEFAULT)
	}

	private companion object {
		val CHECKED =
			setOf(
				ExampleNames.SHUNTING_LOOP,
				ExampleNames.SHUNTING_LOOP_AI,
				ExampleNames.SHUNTING_LOOP_SYNC,
				ExampleNames.CERVENY_UJEZD,
				ExampleNames.CERVENY_UJEZD_AI,
				ExampleNames.CERVENY_UJEZD_SYNC,
				ExampleNames.PRAHA_HLAVNI_NADRAZI,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI,
				ExampleNames.MULTI_TRAIN_LOOP,
				ExampleNames.THREE_TRAIN_LOOP
			)
	}
}
