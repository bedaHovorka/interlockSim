/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): test (c), replayed refusals give the recorded typed denials.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Test (c) of Issue #1482: a replayed command whose commit-time re-check fails (`PRECONDITION_CHANGED`: two trains
 * planned on one snapshot into the same loop track, so the second route's sections are taken at D), and commands
 * refused as `STALE_SNAPSHOT` (lag 3), give the same typed denials as in the recording, in the same order, at the
 * same simulated times.
 */
class ReplayedDenialsEqualTest : CommonKoinTestBase() {
	private val runs =
		LaggedReplayRuns(
			newContext = { CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked() },
			networkXml = NetworkResources.VYHYBNA_XML,
			routeTable = { RouteTableBuilder.build(it) }
		)

	@Test
	fun `a commit-time precondition refusal replays as the same typed denial`() {
		val recording = runs.record(twoTrainsIntoOneTrack(), lag = 0)
		val recordedDenials = recording.outcome.denials()

		val verdict = runs.replay(recording)

		assertThat(recordedDenials.map { it.result }, name = "recorded denial codes").contains("PRECONDITION_CHANGED")
		assertThat(verdict, name = verdict.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat((verdict as ReplayVerdict.Equal).outcome.denials(), name = "replayed denials").isEqualTo(recordedDenials)
	}

	@Test
	fun `a stale refusal replays as the same typed denial`() {
		val recording = runs.record(twoTrainsIntoOneTrack(), lag = 3)
		val recordedDenials = recording.outcome.denials()

		val verdict = runs.replay(recording)

		assertThat(recordedDenials, name = "recorded denials").isNotEmpty()
		assertThat(
			recordedDenials
				.map {
					it.result
				}.distinct(),
			name = "recorded denial codes"
		).isEqualTo(listOf("STALE_SNAPSHOT"))
		assertThat(verdict, name = verdict.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat((verdict as ReplayVerdict.Equal).outcome.denials(), name = "replayed denials").isEqualTo(recordedDenials)
	}

	@Test
	fun `the cycle with one route set and one refused is counted partial`() {
		val recording = runs.record(twoTrainsIntoOneTrack(), lag = 0)

		val figures = CommandStreamFigures.of(recording.commands)

		assertThat(figures.cyclesPartial, name = "partial cycles").isEqualTo(1L)
		assertThat(figures.drainLagDn, name = "D - N").isEqualTo(mapOf(0L to recording.commands.size.toLong()))
	}

	private fun ReplayOutcome.denials(): List<RailwayEvent> = events.filter { it.kind == RailwayEventKind.DENY }

	/**
	 * Admits up to two trains and, once both are on the network (or after tick [ROUTE_ALONE_AFTER]), sets a V2 route
	 * to the next target of every train that holds no unentered route: both entry routes lead into the same loop
	 * track, so the second one planned on the same snapshot finds its sections taken at the drain.
	 */
	private fun twoTrainsIntoOneTrack(): ScriptedPlanner =
		ScriptedPlanner.ruleDriven("two-trains-one-track") { observation, _ ->
			val snapshot = observation.snapshot
			val active = snapshot.trainPerceptions
			val admit =
				if (active.size <
					2
				) {
					observation.queuedTrains.take(1).map { HighLevelCommand.ApproveTrain(it.trainId) }
				} else {
					emptyList()
				}
			val routes =
				if (active.size == 2 || observation.tick > ROUTE_ALONE_AFTER) {
					active
						.filter { train -> snapshot.routes.none { it.trainId == train.trainId && !it.entered } }
						.mapNotNull { train -> NEXT_TARGET[train.signalAheadName]?.let { HighLevelCommand.SetRoute(train.trainId, it) } }
				} else {
					emptyList()
				}
			admit + routes
		}

	private companion object {
		const val ROUTE_ALONE_AFTER = 40L
		val NEXT_TARGET: Map<String?, String> = mapOf("zB" to "doA1", "doA1" to "A", "zA" to "doB1", "doB1" to "B")
	}
}
