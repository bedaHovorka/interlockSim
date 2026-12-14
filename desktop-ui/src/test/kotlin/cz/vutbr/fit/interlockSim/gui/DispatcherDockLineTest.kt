/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.DockQueueFigures
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastSilentCycle
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.testutil.findAllComponents
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JLabel
import javax.swing.SwingUtilities

/**
 * The dispatcher-dock line of #1624: the queue line and the last-cycle line beside the model line of #1587, shown
 * from fixed published values. Headless (not on `AbstractFrameTestBase`), so CI runs it; the refresh is called
 * directly, never through the Swing timer.
 */
@DisplayName("DispatcherControlPanel: the dispatcher-dock line (#1624)")
class DispatcherDockLineTest {
	private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

	/** The plain text of every label: the model line is HTML-wrapped (#1587 fix round 2), so its tags are dropped. */
	private fun labelTexts(panel: DispatcherControlPanel): List<String> =
		findAllComponents(panel, JLabel::class.java).map { plain(it.text) }

	private fun plain(text: String?): String = text.orEmpty().replace(Regex("<[^>]*>"), "")

	@Test
	fun `a panel shows the empty states before a run publishes anything`() {
		onEdt {
			val panel = DispatcherControlPanel()

			assertThat(panel.queueText).isEqualTo("Queues: high 0 / low 0")
			assertThat(panel.lastCycleText).isEqualTo("Last cycle: no silent cycle yet")
		}
	}

	@Test
	fun `the refresh shows the published queue figures and last silent cycle beside the model line`() {
		onEdt {
			val panel = DispatcherControlPanel()
			panel.showModel("Model: thinkingcap-qwen-dispatcher:latest - profile thinkingcap-qwen-dispatcher")
			panel.dockSource = {
				DispatcherDockValues(
					DockQueueFigures(high = 2, low = 1, emergency = 0, oldestAgeSteps = 6L),
					LastSilentCycle(SilentCycleCause.TRANSPORT, simTime = 3_725.0, skippedTrains = 3)
				)
			}

			panel.refreshDockLines()

			assertThat(panel.queueText).isEqualTo("Queues: high 2 / low 1, oldest 6 steps")
			assertThat(panel.lastCycleText).isEqualTo("Last cycle: silent (TRANSPORT) at T=01:02:05, 3 trains skipped")
			assertThat(labelTexts(panel).filter { it.startsWith("Model:") || it.startsWith("Queues:") || it.startsWith("Last") })
				.containsExactly(
					"Model: thinkingcap-qwen-dispatcher:latest - profile thinkingcap-qwen-dispatcher",
					"Queues: high 2 / low 1, oldest 6 steps",
					"Last cycle: silent (TRANSPORT) at T=01:02:05, 3 trains skipped"
				)
			// No line is cut without a tooltip that holds its full text.
			findAllComponents(panel, JLabel::class.java)
				.filter { label ->
					val text = plain(label.text)
					text.startsWith("Queues:") || text.startsWith("Last cycle:") || text.startsWith("Model:")
				}.forEach { assertThat(it.toolTipText, name = "tooltip of ${plain(it.text)}").isEqualTo(plain(it.text)) }
		}
	}

	@Test
	fun `the emergency queue is shown as +E n only when it holds a command`() {
		assertThat(DispatcherDockLines.queueLine(DockQueueFigures(0, 0, emergency = 0, oldestAgeSteps = null)))
			.doesNotContain("+E")
		assertThat(DispatcherDockLines.queueLine(DockQueueFigures(0, 1, emergency = 2, oldestAgeSteps = 1L)))
			.isEqualTo("Queues: high 0 / low 1 +E 2, oldest 1 step")
	}

	@Test
	fun `a rule-based arm shows only the low-level queue it has`() {
		val ruleBased = DockQueueFigures(high = null, low = 0, emergency = 0, oldestAgeSteps = null)
		assertThat(DispatcherDockLines.queueLine(ruleBased))
			.isEqualTo("Queues: low 0")
	}

	@Test
	fun `k is the count of trains in the skipped-trains note, singular for one`() {
		assertThat(DispatcherDockLines.lastCycleLine(LastSilentCycle(SilentCycleCause.NO_TOOL_CALL, 59.6, skippedTrains = 1)))
			.isEqualTo("Last cycle: silent (NO_TOOL_CALL) at T=00:00:59, 1 train skipped")
		assertThat(DispatcherDockLines.lastCycleLine(LastSilentCycle(SilentCycleCause.BREAKER_OPEN, 0.0, skippedTrains = 0)))
			.isEqualTo("Last cycle: silent (BREAKER_OPEN) at T=00:00:00, 0 trains skipped")
	}

	@Test
	fun `a refresh without a source keeps the empty states`() {
		onEdt {
			val panel = DispatcherControlPanel()
			panel.dockSource = null

			panel.refreshDockLines()

			assertThat(panel.queueText).isEqualTo(DispatcherDockLines.QUEUES_EMPTY)
			assertThat(panel.lastCycleText).isEqualTo(DispatcherDockLines.NO_SILENT_CYCLE)
		}
	}

	/**
	 * Tripwire (criteria 3 and 6 of #1624): the dock code reads only the published values. It names no queue, no
	 * queue lock and no simulation object; the refresher reads only the gauge's and the board's published value.
	 */
	@Test
	fun `the dock code names no queue, no lock and no simulation state`() {
		val forbidden =
			listOf(
				"LowLevelCommandQueue",
				"RoutingHandOff",
				"RoutingInbox",
				"EmergencyCommandQueue",
				"SynchronizedObject",
				"synchronized",
				"waitingCommands",
				"waitingPosts",
				".sample(",
				"figures()",
				"ShuntingLoop",
				"interlockSim.objects.",
				"getApprovedTrains",
				"latestDispatchLoopSnapshot",
				"getLatestObservation"
			)
		DOCK_SOURCES.forEach { file ->
			val text = Files.readString(GUI_SOURCES.resolve(file))
			forbidden.forEach { word -> assertThat(text, name = "$file names $word").doesNotContain(word) }
		}
	}

	private companion object {
		val GUI_SOURCES: Path = Path.of("src/main/kotlin/cz/vutbr/fit/interlockSim/gui")
		val DOCK_SOURCES = listOf("DispatcherControlPanel.kt", "DispatcherDockLines.kt", "DispatcherDockRefresher.kt")
	}
}
