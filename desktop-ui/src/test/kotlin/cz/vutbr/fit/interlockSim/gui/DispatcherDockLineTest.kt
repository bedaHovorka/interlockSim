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
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.EmergencyCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherQueueGauge
import cz.vutbr.fit.interlockSim.dispatcher.DockQueueFigures
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastRefusalBoard
import cz.vutbr.fit.interlockSim.dispatcher.planner.LastSilentCycle
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleBoard
import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import cz.vutbr.fit.interlockSim.dispatcher.planner.TrainRefusal
import cz.vutbr.fit.interlockSim.dispatcher.planner.WaitingTrain
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.testutil.findAllComponents
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.Container
import java.lang.ref.WeakReference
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
	fun `each waiting train shows its last refusal with its class, or that none is recorded`() {
		onEdt {
			val panel = DispatcherControlPanel()
			assertThat(panel.waitingLines).containsExactly("Waiting: no train")
			val waiting =
				listOf(
					WaitingTrain("Train #1", null),
					refused("Train #2", DenialCode.NO_FREE_PATH),
					refused("Train #3", DenialCode.TARGET_NOT_NEXT_SECTION),
					refused("Train #4", DenialCode.NO_ROUTE_EXISTS),
					WaitingTrain("Train #5", null),
					WaitingTrain("Train #6", null)
				)
			panel.dockSource = { DispatcherDockValues(null, null, waitingTrains = waiting) }

			panel.refreshDockLines()

			assertThat(panel.waitingLines).containsExactly(
				"Train #1: no refusal recorded",
				"Train #2: refused: no free path (may clear by itself)",
				"Train #3: refused: target not next section (needs a new decision)",
				"Train #4: refused: no route exists (same request fails again)",
				"and 2 more waiting"
			)
			val label = findAllComponents(panel, JLabel::class.java).single { "Train #1" in it.text }
			assertThat(plain(label.toolTipText)).contains("T=00:01:10: the full reason of NO_FREE_PATH")
			assertThat(plain(label.toolTipText)).contains("Train #6: no refusal recorded")
			assertThat(panel.preferredSize.width <= SideDock.DOCK_WIDTH, name = "fits the dock").isTrue()
		}
	}

	@Test
	fun `a run that feeds no refusal board does not say that no train waits`() {
		onEdt {
			val panel = DispatcherControlPanel()
			val refresher = DispatcherDockRefresher(panel)

			refresher.bind(gauge = null, board = null, refusals = LastRefusalBoard())
			assertThat(panel.waitingLines).containsExactly("Waiting: not shown for this run")
			refresher.bind(gauge = null, board = null, refusals = null)
			assertThat(panel.waitingLines).containsExactly("Waiting: not shown for this run")
			refresher.stop()
		}
	}

	@Test
	fun `the tooltip names at most 20 waiting trains`() {
		val details = DispatcherDockLines.waitingDetails((1..55).map { WaitingTrain("Train #$it", null) })

		assertThat(details.size).isEqualTo(21)
		assertThat(details.last()).isEqualTo("and 35 more waiting")
	}

	@Test
	fun `the waiting lines stand below the SEMI_AUTO rows, so Approve and Reject do not move`() {
		onEdt {
			val panel = DispatcherControlPanel()
			val rows = panel.components.toList()
			val waitingRow =
				rows.indexOfFirst { row ->
					row is Container &&
						findAllComponents(row, JLabel::class.java).any { DispatcherDockLines.NO_WAITING_TRAIN in plain(it.text) }
				}

			assertThat(waitingRow > rows.indexOf(panel.semiAutoRows), name = "waiting row below the rows").isTrue()
		}
	}

	private fun refused(
		trainId: String,
		code: DenialCode
	): WaitingTrain = WaitingTrain(trainId, TrainRefusal(Denial.Plain(code, "the full reason of $code"), 70.0))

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
	 * Review thread 3: a stopped refresher keeps the run's last values but not the run. Its source is frozen to the
	 * values read at the stop, so the gauge (whose emergency queue's tick source holds the run's loop and context) and
	 * the silent-cycle board can be collected after the run ends.
	 */
	@Test
	fun `a stopped refresher keeps the last values and lets the gauge and the boards go`() {
		val panel = onEdtResult { DispatcherControlPanel() }
		val refresher = onEdtResult { DispatcherDockRefresher(panel) }
		val (gauge, board, refusals) = bindRunValues(refresher)

		onEdt { refresher.stop() }

		awaitCollected(gauge, "the gauge")
		awaitCollected(board, "the silent-cycle board")
		awaitCollected(refusals, "the refusal board")
		onEdt {
			val shown =
				DispatcherDockValues(
					DockQueueFigures(high = null, low = 0, emergency = 1, oldestAgeSteps = null),
					LastSilentCycle(SilentCycleCause.TRANSPORT, simTime = 3_725.0, skippedTrains = 2),
					waitingTrains = listOf(WaitingTrain("Train #1", null)),
					atRunEnd = true
				)
			assertThat(panel.dockSource?.invoke(), name = "the frozen source").isEqualTo(shown)
			panel.refreshDockLines()
			assertThat(panel.queueText).isEqualTo("Queues: low 0 +E 1")
			assertThat(panel.lastCycleText).isEqualTo("Last cycle: silent (TRANSPORT) at T=01:02:05, 2 trains skipped")
			assertThat(panel.waitingLines).containsExactly("At run end:", "Train #1: no refusal recorded")
		}
	}

	/** Binds [refresher] to a run's gauge and boards with fixed values; only weak references leave this frame. */
	private fun bindRunValues(
		refresher: DispatcherDockRefresher
	): Triple<WeakReference<DispatcherQueueGauge>, WeakReference<SilentCycleBoard>, WeakReference<LastRefusalBoard>> {
		val emergency = EmergencyCommandQueue { 0L }
		emergency.post(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L))
		val gauge = DispatcherQueueGauge().apply { attach(high = null, low = null, emergency = emergency) }
		gauge.sample(tick = 1L)
		val board = SilentCycleBoard()
		board.publish(LastSilentCycle(SilentCycleCause.TRANSPORT, simTime = 3_725.0, skippedTrains = 2))
		val refusals = LastRefusalBoard()
		refusals.attach {
			DispatchLoopSnapshot.EMPTY.copy(queuedTrains = listOf(QueuedTrainObservation("Train #1", "B", "A")))
		}
		onEdt { refresher.bind(gauge, board, refusals = refusals) }
		return Triple(WeakReference(gauge), WeakReference(board), WeakReference(refusals))
	}

	private fun awaitCollected(
		ref: WeakReference<*>,
		name: String
	) {
		repeat(GC_ATTEMPTS) {
			if (ref.get() == null) return
			System.gc()
			Thread.sleep(GC_PAUSE_MILLIS)
		}
		assertThat(ref.get(), name = "$name after the stop").isNull()
	}

	private fun <T> onEdtResult(block: () -> T): T {
		var result: T? = null
		onEdt { result = block() }
		@Suppress("UNCHECKED_CAST")
		return result as T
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
		const val GC_ATTEMPTS = 50
		const val GC_PAUSE_MILLIS = 20L
		val GUI_SOURCES: Path = Path.of("src/main/kotlin/cz/vutbr/fit/interlockSim/gui")
		val DOCK_SOURCES = listOf("DispatcherControlPanel.kt", "DispatcherDockLines.kt", "DispatcherDockRefresher.kt")
	}
}
