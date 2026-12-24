/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1482): test (a), the scripted record and replay on shuntingLoop.
 */
package cz.vutbr.fit.interlockSim.command.replay

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlanner
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import org.koin.core.component.get
import kotlin.test.Test

/**
 * Test (a) of Issue #1482: the scripted source of #1479 drives `shuntingLoop` inline (O = N = D), the run is
 * recorded, and a replay with no dispatcher thread gives a byte-equal railway outcome, every time. commonTest, so
 * linuxX64 runs it too; every record and replay runs on the test thread, one after the other (kDisco F7). The 50
 * repetitions are in the JVM-only `ScriptedRecordReplayByteEqualHeavyTest` (Issue #1821).
 */
class ScriptedRecordReplayByteEqualTest : CommonKoinTestBase() {
	private val runs =
		LaggedReplayRuns(
			newContext = { CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked() },
			networkXml = NetworkResources.VYHYBNA_XML
		)

	@Test
	fun `a scripted shuntingLoop run replays byte-equal every time`() {
		repeat(REPEATS) { attempt ->
			runs.assertScriptedRunReplaysByteEqual("attempt $attempt")
		}
	}

	@Test
	fun `every recorded command of an inline run has O equal N equal D`() {
		val recording = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)

		recording.commands.forEach {
			assertThat(it.drainLagFromObservation, name = "D - O of seq ${it.seq}").isEqualTo(0L)
			assertThat(it.drainLagFromSnapshot, name = "D - N of seq ${it.seq}").isEqualTo(0L)
		}
		assertThat(recording.commands.map { it.seq }).isEqualTo(recording.commands.indices.map { it.toLong() })
	}

	@Test
	fun `two recordings in one process name their trains differently and still compare equal`() {
		val first = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)
		val second = runs.record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)

		assertThat(second.trains.first(), name = "process-wide names").isNotEqualTo(first.trains.first())
		assertThat(ReplayComparator.firstDifference(first.outcome, second.outcome), name = "difference").isEqualTo(null)
	}

	@Test
	fun `a scripted run with route renewals replays byte-equal`() {
		val recording = runs.record(renewingTwoTrains(), lag = 0)

		val verdict = runs.replay(recording)

		assertThat(verdict, name = "verdict").isInstanceOf(ReplayVerdict.Equal::class)
		val renewals = recording.commands.count { it.command is LowLevelCommand.RenewRoute }
		assertThat(renewals, name = "recorded renewals").isGreaterThan(1)
		assertThat(recording.outcome.figures["routeRenewals"], name = "renewals carried out")
			.isEqualTo(renewals.toString())
		assertThat(recording.outcome.exits.size, name = "recorded exits").isEqualTo(2)
	}

	/**
	 * The two-train script of [ScriptedPlannerScripts.shuntingLoopTwoTrains] with renewals (Issue #1589): each train's
	 * route is renewed twice by its id, as the snapshot's `routes` facet shows it, between its route requests.
	 */
	private fun renewingTwoTrains(): ScriptedPlanner {
		val twoTrains = ScriptedPlannerScripts.shuntingLoopTwoTrains()
		return ScriptedPlanner.ruleDriven("shuntingLoop-two-trains-renewing") { observation, _ ->
			val scripted = twoTrains.commandsAt(observation)
			val ordinal = RENEWALS_BY_TICK[observation.tick] ?: return@ruleDriven scripted
			val train = twoTrains.generatedTrains.nameOf(ordinal)
			scripted +
				observation.snapshot.routes
					.filter { it.trainId == train }
					.map { HighLevelCommand.RenewRoute(it.routeId) }
		}
	}

	private companion object {
		const val REPEATS = 3

		/** The ticks a route of a train is renewed at, with the train's generation ordinal. */
		val RENEWALS_BY_TICK = mapOf(4L to 1, 5L to 1, 29L to 2, 30L to 2)
	}
}

private const val SCRIPTED_COMMANDS = 6

/** Records the scripted two-train `shuntingLoop` run inline, replays it and asserts a byte-equal railway outcome. */
internal fun LaggedReplayRuns.assertScriptedRunReplaysByteEqual(attempt: String) {
	val recording = record(ScriptedPlannerScripts.shuntingLoopTwoTrains(), lag = 0)

	val verdict = replay(recording)

	assertThat(verdict, name = "verdict of $attempt").isInstanceOf(ReplayVerdict.Equal::class)
	assertThat(recording.commands.size, name = "recorded commands").isEqualTo(SCRIPTED_COMMANDS)
	assertThat(recording.outcome.exits.size, name = "recorded exits").isEqualTo(2)
	assertThat(recording.outcome.events.size, name = "recorded events").isGreaterThan(SCRIPTED_COMMANDS)
}
