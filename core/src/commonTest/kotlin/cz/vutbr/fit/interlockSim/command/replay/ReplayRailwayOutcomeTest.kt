/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): ADR part 1 §6, the replay proof that reads the ring buffer.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.RouteTableBuilder
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import org.koin.core.component.get
import kotlin.test.Test

/**
 * ADR part 1 §6, `ReplayRailwayOutcomeTest` (Issue #1482): runs recorded through the test-only lagged inline
 * translator with lag m ∈ {0, 1, 2, 3} (translate at N, drain at D = N + m; m = 3 gives `STALE_SNAPSHOT`), each
 * replayed with no dispatcher thread against the ring buffer, equal to its own recording. The script plans V2
 * `set_route` commands, whose translation reads the snapshot N (the train's origin), so a lagged translation
 * differs from one against live state at D. A recording whose snapshot N is not kept fails with a typed error and
 * never falls back to live state.
 *
 * commonTest has no tags: this is the `integration-test` row of the ADR, run with the unit tests on JVM and
 * linuxX64, record and replay one after the other (kDisco F7).
 */
class ReplayRailwayOutcomeTest : CommonKoinTestBase() {
	private fun context(): DefaultSimulationContext =
		CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()

	private val runs =
		LaggedReplayRuns(
			newContext = ::context,
			networkXml = NetworkResources.VYHYBNA_XML,
			routeTable = { RouteTableBuilder.build(it) }
		)

	@Test
	fun `every lag from 0 to 3 replays equal to its own recording`() {
		for (lag in 0..3) {
			val recording = runs.record(v2Planner(), lag)

			val verdict = runs.replay(recording)

			assertThat(verdict, name = "lag $lag: ${verdict.message}").isInstanceOf(ReplayVerdict.Equal::class)
			assertThat(recording.commands, name = "lag $lag commands").isNotEmpty()
			assertThat(recording.commands.all { it.drainLagFromSnapshot == lag.toLong() }, name = "lag $lag: D - N").isTrue()
		}
	}

	@Test
	fun `lag 3 is refused STALE_SNAPSHOT and the replay refuses the same commands`() {
		val recording = runs.record(v2Planner(), lag = 3)

		val verdict = runs.replay(recording)

		assertThat(recording.commands.map { it.result }.distinct()).isEqualTo(listOf("STALE_SNAPSHOT"))
		assertThat(verdict).isInstanceOf(ReplayVerdict.Equal::class)
		val denials = (verdict as ReplayVerdict.Equal).outcome.events.filter { it.kind == RailwayEventKind.DENY }
		assertThat(denials.map { it.result }.distinct()).isEqualTo(listOf("STALE_SNAPSHOT"))
		assertThat(denials.size).isEqualTo(recording.commands.size)
	}

	@Test
	fun `a lagged replay translates against snapshot N where live state at D would give other commands`() {
		val recording = runs.record(v2Planner(), lag = 2)
		val table = RouteTableBuilder.build(context())
		var differing = 0
		var compared = 0

		val verdict =
			runs.replay(recording) { due, drainSnapshot ->
				compared++
				val atDrain =
					due.parents.distinct().flatMap { parent ->
						CommandTranslator.translate(drainSnapshot, table, listOf(parent), null, 0L).batch.commands
					}
				val atN = due.batch.commands
				if (atDrain.map(CommandCodec::encode) != atN.map(CommandCodec::encode)) differing++
			}

		assertThat(verdict, name = verdict.message).isInstanceOf(ReplayVerdict.Equal::class)
		assertThat(compared, name = "batches replayed").isGreaterThan(0)
		assertThat(differing, name = "batches whose translation at D differs from the one at N").isGreaterThan(0)
	}

	@Test
	fun `a snapshot N missing from the ring buffer fails the replay with a typed error`() {
		val recording = runs.record(v2Planner(), lag = 1)
		val first = recording.commands.first()
		// N one tick after D: a snapshot no ring buffer can hold at D, as in a corrupt recording.
		val corrupt =
			recording.copy(commands = listOf(first.copy(snapshotTick = first.drainTick + 1)) + recording.commands.drop(1))

		val verdict = runs.replay(corrupt)

		assertThat(verdict).isInstanceOf(ReplayVerdict.Failed::class)
		assertThat((verdict as ReplayVerdict.Failed).failure).isEqualTo(
			ReplayFailure.MissingSnapshot(
				first.cycleId,
				first.drainTick + 1,
				first.drainTick,
				((first.drainTick - 2)..first.drainTick).filter { it >= 1 }
			)
		)
		assertThat(verdict.message).contains("Replay failed: cycle ${first.cycleId} needs snapshot N=")
	}

	/**
	 * Admits one queued train whenever no train is on the network, and sets a V2 route to the next target of
	 * every admitted train that holds no route: zB to doA1 to A, and zA to doB1 to B.
	 */
	private fun v2Planner(): ScriptedPlanner =
		ScriptedPlanner.ruleDriven("v2-next-section") { observation, _ ->
			val snapshot = observation.snapshot
			val active = snapshot.trainPerceptions
			val admit =
				if (active.isEmpty()) {
					observation.queuedTrains.take(1).map { HighLevelCommand.ApproveTrain(it.trainId) }
				} else {
					emptyList()
				}
			val routes =
				active
					.filter { train -> snapshot.routes.none { it.trainId == train.trainId && !it.entered } }
					.mapNotNull { train ->
						NEXT_TARGET[train.signalAheadName]?.let { HighLevelCommand.SetRoute(train.trainId, it) }
					}
			admit + routes
		}

	private companion object {
		val NEXT_TARGET: Map<String?, String> = mapOf("zB" to "doA1", "doA1" to "A", "zA" to "doB1", "doB1" to "B")
	}
}
