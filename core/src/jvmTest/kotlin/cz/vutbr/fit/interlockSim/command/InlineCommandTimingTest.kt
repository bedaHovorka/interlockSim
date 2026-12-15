/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 1 R8): O = N = D for every inline command.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.wireInlineCommandSource
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.component.get

/**
 * ADR part 1 §2, "Inline arms": the translator runs on the simulation thread inside the control step, after
 * the tick's observation is published and before the drain, so every command of an inline arm has
 * O = N = D and D − N = 0. Pinned on the two inline wirings of `:core` over full runs: the synchronous
 * rule-based dispatcher of the `*Sync` twins and `:fast-sim` on `shuntingLoop` and `cervenyUjezd`, and the
 * scripted CI twin of #1479. The agent stack's rule-based arm is pinned by the #895 bracket and
 * `ControlArmGoldenOutcomeTest`, and its applier by `ScriptedPlannerThroughTranslatorTest`.
 */
@Tag("integration-test")
class InlineCommandTimingTest : KoinTestBase() {
	private fun assertEveryCommandInline(commits: List<CommandCommit>) {
		assertThat(commits.size, name = "commands drained").isGreaterThan(0)
		val offTick = commits.filterNot { it.observedTick == it.snapshotTick && it.snapshotTick == it.drainTick }
		assertThat(offTick, name = "commands with O, N and D not all equal").isEmpty()
		assertThat(commits.filter { it.snapshotTick <= 0L }, name = "commands planned on the empty snapshot").isEmpty()
	}

	private fun runSync(
		context: DefaultSimulationContext,
		endTime: Long
	): List<CommandCommit> {
		val commits = mutableListOf<CommandCommit>()
		context.getInOuts()
		val loop = ShuntingLoop(context, endTime)
		wireSynchronousDispatcher(context, loop, commitObserver = commits::add)
		context.setMainProcess(loop)
		context.run()
		return commits
	}

	@Test
	fun `every command of the synchronous dispatcher on shuntingLoop has O N and D equal`() {
		assertEveryCommandInline(runSync(loadVyhybnaContext(), endTime = 600L))
	}

	@Test
	fun `every command of the synchronous dispatcher on cervenyUjezd has O N and D equal`() {
		val context = CommonTestFixtures.parseSimulationContext(NetworkResources.CERVENY_UJEZD_XML, get()).tracked()

		assertEveryCommandInline(runSync(context, endTime = 600L))
	}

	@Test
	fun `every command of the scripted CI twin has O N and D equal`() {
		val commits = mutableListOf<CommandCommit>()
		val context = loadVyhybnaContext()
		context.getInOuts()
		val loop = ShuntingLoop(context, ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME)
		wireInlineCommandSource(
			context,
			loop,
			ScriptedPlannerScripts.shuntingLoopTwoTrains(),
			buildRouteTable(context),
			commitObserver = commits::add
		)
		context.setMainProcess(loop)
		context.run()

		assertEveryCommandInline(commits)
	}
}
