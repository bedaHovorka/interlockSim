/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventKind
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayVerdict
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The replay of a stream with repeated approvals (Issue #1923). A repeat is recorded as `DENY APPROVE_REJECTED` now;
 * before, it was `COMMIT Admitted`. A recording of an older build is refused by the build in its header, and one of an
 * unpinned build (a development tree) differs at its first repeat, which the caveat of the verdict explains.
 */
@Tag("integration-test")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RepeatedApprovalReplayTest : DispatcherKoinTestBase() {
	private val runs = RoutedReplayRuns()

	/** The rule-based planner, whose every approval is asked for twice. */
	private fun repeatingPlanner(loop: ShuntingLoop): DispatcherPlanner {
		val rules = RoutedReplayRuns.ruleBasedPlanner(loop)
		return object : DispatcherPlanner by rules {
			override suspend fun plan(observation: DispatchObservation): List<HighLevelCommand> =
				rules.plan(observation).flatMap { if (it is HighLevelCommand.ApproveTrain) listOf(it, it) else listOf(it) }
		}
	}

	@Test
	fun `a recording with repeated approvals replays byte-equal, and an older one is not taken as equal`() {
		val recording = runs.record(planner = ::repeatingPlanner)
		val refused = recording.outcome.events.filter { it.result == DenialCode.APPROVE_REJECTED.name }
		assertThat(refused.size, name = "refused repeats").isGreaterThan(0)

		assertThat(runs.replay(recording), name = "same build").isInstanceOf(ReplayVerdict.Equal::class)

		val older =
			recording.copy(
				outcome =
					recording.outcome.copy(
						events =
							recording.outcome.events.map {
								if (it in refused) it.copy(kind = RailwayEventKind.COMMIT, result = "Admitted") else it
							}
					)
			)
		assertThat(runs.replay(older), name = "older unpinned build").isInstanceOf(ReplayVerdict.Different::class)
		val pinned = older.copy(header = older.header.copy(build = "1.0+0123456"))
		val verdict = runs.replay(pinned) as ReplayVerdict.Refused
		assertThat(verdict.mismatch.field, name = "older pinned build").isEqualTo(ReplayHeader.FIELD_BUILD)
	}
}
