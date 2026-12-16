/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.6 (Issue #1644): a train name finds its plan row through the train number; the plan is built once.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.ports.TrainPlanHolder
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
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
 * Runs the rule-based control arm of the 16-train level (Issue #1644) for two seeds and pins the key of the plan: the
 * run-local name of each planned train, the name the planning snapshot carries, finds its plan row through the
 * timetable train number (`ShuntingLoop.plannedTrainNumberOf`), and that row is the train's (its entry and exit
 * InOuts). The plan read after the run is the instance installed at wiring: built once, never rebuilt per control
 * step.
 */
@Tag("integration-test")
@DisplayName("Train plan key (#1644): a snapshot train name finds its plan row through the train number")
class TrainPlanKeyMappingTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private companion object {
		/** Long enough for most of the level's trains to enter (the last planned entry is minute 55). */
		const val HORIZON = "2400"
	}

	@ParameterizedTest(name = "seed {0}")
	@ValueSource(longs = [3L, 11L])
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `each planned train name finds its row through its train number`(
		seed: Long,
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			val context =
				get<ExampleRegistry>().ruleBasedAgentShuntingLoopExample(
					get(),
					arrayOf("example", example, HORIZON),
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					prahaLevel16Traffic(seed, ArrivalDisturbance.Normal(seed))
				) as DefaultSimulationContext
			val holder = context.scope.get<TrainPlanHolder>()
			val wiredPlan = holder.plan
			val loop = context.mainProcess as ShuntingLoop

			get<Main>().runExampleContext(context, HORIZON.toDouble(), example)

			assertThat(holder.plan, name = "plan after the run").isSameInstanceAs(wiredPlan)
			val entered = loop.getPlannedEntryLog()
			assertThat(entered.size, name = "entered trains of seed $seed").isGreaterThan(0)
			entered.forEach { train ->
				val row = holder.rowOf(train.trainName)
				assertThat(row, name = "row of ${train.trainName}").isNotNull()
				assertThat(row?.trainNumber, name = "number of ${train.trainName}").isEqualTo(train.number)
				assertThat(row?.entryInOutName, name = "entry of ${train.trainName}").isEqualTo(train.origin)
				assertThat(row?.exitInOutName, name = "exit of ${train.trainName}").isEqualTo(train.destination)
			}
			val snapshot = loop.latestDispatchLoopSnapshot()
			val snapshotNames =
				snapshot.queuedTrains.map { it.trainId } + snapshot.snapshot.trainPerceptions.map { it.trainId }
			snapshotNames.forEach { name ->
				assertThat(holder.rowOf(name), name = "row of snapshot train $name").isNotNull()
			}
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
	}
}
