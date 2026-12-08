/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): the scripted source of #1479 through the translator and the low-level queue, 10 runs byte-equal.
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runScriptedThroughQueue
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Issue #1480 acceptance: the #1479 scripted source on `shuntingLoop`, 10 runs through the translator and
 * the low-level queue (the inline reading of "through both queues", ADR part 1 §3.4), byte-equal. Each run
 * goes through the agent stack's applier ([DispatchDecisionApplier.applyCommands]) and writes its run JSON;
 * the ten files are equal byte for byte once the wall-clock measurements are masked ([WALL_CLOCK], the
 * run's own speed, never a railway or dispatching value; #1482 defines byte-equal for replay), and every
 * command of every run has O = N = D.
 */
@Tag("integration-test")
class ScriptedPlannerThroughTranslatorTest : DispatcherKoinTestBase() {
	@Test
	fun `ten scripted shuntingLoop runs through the translator write byte-equal run JSON`(
		@TempDir dir: Path
	) {
		val files =
			(1..RUNS).map { index ->
				val commits = mutableListOf<CommandCommit>()
				val run =
					runScriptedThroughQueue(
						context = TestFixtures.newShuntingSimulationContext().tracked(),
						planner = ScriptedPlannerScripts.shuntingLoopTwoTrains(),
						endTime = ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME,
						commitObserver = commits::add
					)
				assertThat(commits.size, name = "run $index commands drained").isGreaterThan(0)
				assertThat(
					commits.filterNot { it.observedTick == it.snapshotTick && it.snapshotTick == it.drainTick },
					name = "run $index commands with O N and D not all equal"
				).isEmpty()
				assertThat(run.railwayOutcome.trainsExited, name = "run $index trains exited").isEqualTo(2)
				val written = DefaultRunSnapshotStore(dir.resolve("run$index")).write(run.snapshot)
				String(Files.readAllBytes(written)).replace(WALL_CLOCK, "\"$1\": <wall clock>")
			}

		files.drop(1).forEachIndexed { index, json ->
			assertThat(json, name = "run ${index + 2} against run 1").isEqualTo(files.first())
		}
	}

	private companion object {
		const val RUNS = 10

		/** The wall-clock measurements of a run JSON: how fast the host ran it. */
		val WALL_CLOCK = Regex(""""(wallSeconds|processWallSeconds|realTimeRatio|latency\w*Ms)": [^,\n}]*""")
	}
}
