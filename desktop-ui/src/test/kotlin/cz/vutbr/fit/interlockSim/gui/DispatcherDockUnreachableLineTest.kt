/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.ExampleRegistry
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.agents.CycleHistory
import cz.vutbr.fit.interlockSim.dispatcher.planner.LlmReachability
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.koin.core.module.Module
import org.koin.test.get
import javax.swing.SwingUtilities

/**
 * Ollama lost mid-run in the GUI (Issue #1626): the dispatcher dock shows "LLM unreachable since T" while the run's
 * reachability board is on, and the Warnings tab gets one WARNING entry per outage; no dialog opens. Headless: the
 * refresh is driven by `start`/`stop`, never by the Swing timer.
 */
@DisplayName("The dispatcher dock's unreachable line and its Warnings entry (Issue #1626)")
class DispatcherDockUnreachableLineTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

	private fun llmContext(): DefaultSimulationContext =
		createExampleContext(
			get<ExampleRegistry>(),
			get<SimulationContextFactory>(),
			"createShuntingLoopAIExample",
			ExampleNames.SHUNTING_LOOP_AI
		).tracked()

	@Test
	fun `the line is hidden while the run reaches Ollama and reads unreachable since T while it does not`() {
		onEdt {
			val panel = DispatcherControlPanel()
			var reachability = LlmReachability.REACHABLE
			panel.dockSource = { DispatcherDockValues(null, null, reachability) }

			panel.refreshDockLines()
			assertThat(panel.isUnreachableShown, name = "reachable").isFalse()

			reachability = LlmReachability(unreachableSince = 3_725.0, outages = 1)
			panel.refreshDockLines()
			assertThat(panel.isUnreachableShown, name = "unreachable").isTrue()
			assertThat(panel.unreachableText).isEqualTo("LLM unreachable since T=01:02:05")

			reachability = reachability.copy(unreachableSince = null)
			panel.refreshDockLines()
			assertThat(panel.isUnreachableShown, name = "back").isFalse()
		}
	}

	@Test
	fun `each outage lists one Warnings entry, from on to off`() {
		val context = llmContext()
		val board = context.scope.get<CycleHistory>().reachabilityBoard
		val entries = mutableListOf<Double>()
		onEdt {
			val panel = DispatcherControlPanel()
			val refresher = DispatcherDockRefresher(panel, onUnreachable = { entries += it })
			refresher.start(context)
			assertThat(entries, name = "before an outage").isEmpty()

			board.onCycle(SilentCycleCause.TRANSPORT, 30.0, gotReply = false)
			board.onCycle(SilentCycleCause.BREAKER_OPEN, 40.0, gotReply = false)
			refresher.refreshNow()
			assertThat(panel.unreachableText).isEqualTo("LLM unreachable since T=00:00:30")
			refresher.refreshNow()
			assertThat(entries, name = "one entry for the first outage").containsExactly(30.0)

			// An outage that began and ended between two refreshes still lists its entry.
			board.onCycle(null, 50.0, gotReply = true)
			board.onCycle(SilentCycleCause.TRANSPORT, 60.0, gotReply = false)
			board.onCycle(null, 70.0, gotReply = true)
			refresher.stop()
			assertThat(panel.isUnreachableShown, name = "after the reply").isFalse()
			assertThat(entries, name = "one entry per outage").containsExactly(30.0, 60.0)
		}
	}

	@Test
	fun `several outages between two refreshes each list their own T`() {
		val context = llmContext()
		val board = context.scope.get<CycleHistory>().reachabilityBoard
		val entries = mutableListOf<Double>()
		onEdt {
			val refresher = DispatcherDockRefresher(DispatcherControlPanel(), onUnreachable = { entries += it })
			refresher.start(context)

			board.onCycle(SilentCycleCause.TRANSPORT, 20.0, gotReply = false)
			board.onCycle(null, 30.0, gotReply = true)
			board.onCycle(SilentCycleCause.TRANSPORT, 40.0, gotReply = false)
			board.onCycle(null, 50.0, gotReply = true)
			board.onCycle(SilentCycleCause.TRANSPORT, 60.0, gotReply = false)
			refresher.refreshNow()
			refresher.stop()
		}

		assertThat(entries, name = "one entry per outage, each with its T").containsExactly(20.0, 40.0, 60.0)
	}

	@Test
	fun `the Warnings entry is one WARNING notice and opens no dialog`() {
		val notices = mutableListOf<CollisionWarning.RunNotice>()
		onEdt {
			RunEndDisplay(mockk(relaxed = true), { notices += it }).llmUnreachable(30.0)
		}

		assertThat(notices.map { it.text }).containsExactly("LLM unreachable since T=00:00:30")
		assertThat(notices.single().severity).isEqualTo(CollisionWarning.Severity.WARNING)
		assertThat(notices.single().author).isEqualTo(ActionAuthor.LLM.name)
		assertThat(notices.single().time).isEqualTo(30.0)
	}

	@Test
	fun `a rule-based run has no unreachable line`() {
		val ruleBased =
			createExampleContext(
				get<ExampleRegistry>(),
				get<SimulationContextFactory>(),
				"createShuntingLoopExample",
				ExampleNames.SHUNTING_LOOP
			).tracked()
		val entries = mutableListOf<Double>()
		onEdt {
			val panel = DispatcherControlPanel()
			val refresher = DispatcherDockRefresher(panel, onUnreachable = { entries += it })
			refresher.start(ruleBased)
			ruleBased.scope
				.getOrNull<CycleHistory>()
				?.reachabilityBoard
				?.onCycle(SilentCycleCause.TRANSPORT, 1.0, false)
			refresher.stop()

			assertThat(panel.isUnreachableShown).isFalse()
		}
		assertThat(entries).isEmpty()
	}
}
