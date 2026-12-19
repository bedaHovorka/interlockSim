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
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RailwayOutcome
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The vyhybna and Červený Újezd loops read their traffic seed from the fourth `example` argument (Issue #1636; ruling
 * of the traffic-simulation-expert): the same seed gives the same arrivals, seed 7 gives other arrivals than seed 0,
 * and seed 0 is the run without the argument, so the #895 bracket and the control-arm goldens stay as they are.
 */
@Tag("integration-test")
@DisplayName("#1636 — a loop example's traffic seed drives its arrivals")
class TrafficSeedArrivalsTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@TempDir
	lateinit var runsRoot: Path

	/**
	 * Runs [example] once with the fourth argument [seed] and returns its railway outcome. The runs root reaches the
	 * run through the [DispatcherRunConfig] singleton, which reads it once per Koin start, so every run of one test
	 * writes under [runsRoot] and the new run JSON is the one that was not there before.
	 */
	private fun outcomeOf(
		example: String,
		seed: String?
	): RailwayOutcome {
		val store = DefaultRunSnapshotStore(runsRoot)
		val before = store.readAll(runsRoot).map { it.runId }.toSet()
		val args = listOfNotNull("example", example, END_TIME, seed).toTypedArray()
		val factory = checkNotNull(get<ExampleRegistry>().examples[example])
		val context = factory(get(), args) as DefaultSimulationContext
		get<Main>().runExampleContext(context, END_TIME.toDouble(), example)
		// The wall-clock figures differ from run to run; every railway figure is simulated and must not.
		return store
			.readAll(runsRoot)
			.single { it.runId !in before }
			.railwayOutcome
			.copy(wallSeconds = null, realTimeRatio = null)
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = [ExampleNames.SHUNTING_LOOP, ExampleNames.CERVENY_UJEZD])
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the same seed gives the same arrivals and seed 7 differs from seed 0`(example: String) {
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			assertSeedDrivesArrivals(example)
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
	}

	private fun assertSeedDrivesArrivals(example: String) {
		val seven = outcomeOf(example, "7")
		val sevenAgain = outcomeOf(example, "7")
		val zero = outcomeOf(example, "0")
		val none = outcomeOf(example, null)

		assertThat(sevenAgain, name = "$example seed 7 twice").isEqualTo(seven)
		assertThat(zero, name = "$example seed 0 and no seed argument").isEqualTo(none)
		assertThat(seven, name = "$example seed 7 against seed 0").isNotEqualTo(zero)
	}

	private companion object {
		const val END_TIME = "600"
	}
}
