/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): test (e), the comparator is not vacuous.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Test (e) of Issue #1482: one changed recorded command makes the replay report a difference, by index and field;
 * and the comparator names the first differing field of an event, an exit, a figure and an author counter.
 */
class ReplayComparatorNotVacuousTest : CommonKoinTestBase() {
	private val runs =
		LaggedReplayRuns(
			newContext = { CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked() },
			networkXml = NetworkResources.VYHYBNA_XML
		)

	@Test
	fun `a replay of a recording with one changed command reports the first difference`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val changed =
			recording.commands.map { command ->
				val parent = command.parent
				if (command.seq == 1L && parent is HighLevelCommand.ReservePath) {
					command.copy(parent = parent.copy(toTargetName = "doB1"))
				} else {
					command
				}
			}
		assertThat(changed[1].parent, name = "the changed command")
			.isEqualTo(HighLevelCommand.ReservePath(recording.trains.first(), "zB", "doB1"))

		val verdict = runs.replay(recording.copy(commands = changed))

		assertThat(verdict).isInstanceOf(ReplayVerdict.Different::class)
		assertThat(verdict.message).contains("Replay differs: First difference in")
	}

	@Test
	fun `an event differing in one field is reported by index and field`() {
		val base = outcome(RailwayEvent(1.0, RailwayEventKind.RESERVE, "T1", "(1,1)-(2,1)", ""))
		val other = outcome(RailwayEvent(1.0, RailwayEventKind.RESERVE, "T2", "(1,1)-(2,1)", ""))

		val difference = ReplayComparator.firstDifference(base, other)

		assertThat(difference).isEqualTo(ReplayDifference(ReplayComparator.EVENTS, 1, "train", "T1", "T2"))
	}

	@Test
	fun `simTime is compared exactly`() {
		val base = outcome(RailwayEvent(1.0, RailwayEventKind.ENTER, "T1", "", ""))
		val other = outcome(RailwayEvent(1.0 + 1e-12, RailwayEventKind.ENTER, "T1", "", ""))

		assertThat(ReplayComparator.firstDifference(base, other)?.field).isEqualTo("simTime")
	}

	@Test
	fun `a missing event a changed figure and a changed author counter are each reported`() {
		val base = outcome(RailwayEvent(1.0, RailwayEventKind.ENTER, "T1", "", ""))

		assertThat(ReplayComparator.firstDifference(base, base.copy(events = base.events.dropLast(1))))
			.isEqualTo(ReplayDifference(ReplayComparator.EVENTS, 1, ReplayComparator.MISSING, "(1.0, ENTER, T1, , )", "nothing"))
		assertThat(ReplayComparator.firstDifference(base, base.copy(figures = mapOf("endTime" to "121.0")))?.field)
			.isEqualTo("endTime")
		assertThat(ReplayComparator.firstDifference(base, base.copy(authorCounters = mapOf("LLM" to 7L)))?.section)
			.isEqualTo(ReplayComparator.AUTHORS)
		assertThat(ReplayComparator.firstDifference(base, base)).isEqualTo(null)
		assertThat(ReplayComparator.firstDifference(base, base.copy(exits = emptyList()))).isNotNull()
	}

	private fun outcome(last: RailwayEvent): ReplayOutcome =
		ReplayOutcome(
			events = listOf(RailwayEvent(0.5, RailwayEventKind.ENTER, "T1", "", ""), last),
			figures = mapOf("endTime" to "120.0"),
			exits = listOf(TrainExit("T1", "A", 50.0)),
			authorCounters = mapOf("LLM" to 6L)
		)
}
