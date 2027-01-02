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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.planner.WaitingTrain
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import java.awt.Color
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * Control panel for the AI dispatcher, implementing Goal 10 SP2b.6 (Issue #561).
 *
 * Provides:
 * - A mode selector combo box (AUTO / SEMI_AUTO / MANUAL) with visual indicator
 * - A "Why this route?" button to display the last decision's rationale
 * - Sync with [DispatcherModeState] at the moment [modeState] is assigned
 * - Thread-safe EDT integration for mode changes
 *
 * **Layout Structure:**
 * ```
 * ┌──────────────────────────────┐
 * │ Mode: [AUTO ▼]  ● Active     │
 * │ [Why this route?]            │
 * │ Model: <tag> - profile <id>  │
 * │ Queues: high n / low m, ...  │
 * │ Last cycle: silent (CAUSE).. │
 * │ (SEMI_AUTO rows)             │
 * │ Train #3: refused: conflict..│
 * └──────────────────────────────┘
 * ```
 * Rows without a fixed size, so the panel fits the side dock of [Frame] (Issue #1421). The model row (owner ruling
 * R52, Issue #1587) names the model of an LLM run from its start, HTML-wrapped at [MODEL_TEXT_WIDTH] so its text
 * cannot push the panel past the dock; see [DispatcherModelLine]. The queue row and the last-cycle row (Issue #1624)
 * show the published values of [dockSource] at each [refreshDockLines]; see [DispatcherDockLines]. Every row keeps
 * its full text in its tooltip, so a row the narrow dock cuts is still readable.
 *
 * **Integration:**
 * - Direct-constructed by [Frame] (one panel per main window); not Koin-injected.
 * - Bound to the per-context [DispatcherModeState] (a scoped Koin binding in
 *   `dispatcherAgentModule`) on simulation start via
 *   [cz.vutbr.fit.interlockSim.gui.SimulationRunWiring.wireDispatcherControlPanel].
 * - Callbacks ([onModeChanged], [onRationale]) route user actions to the simulation
 *
 * **SEMI_AUTO approval:**
 * Selecting SEMI_AUTO records the operator's choice in [DispatcherModeState] via
 * [onModeChanged]. In SEMI_AUTO mode each decision waits as a non-modal row in [semiAutoRows] (Issue #1619),
 * bound by [cz.vutbr.fit.interlockSim.gui.SimulationRunWiring.wireDispatcherControlPanel] on sim start. The
 * operator clicks Approve or Reject on the row; the simulation never waits.
 *
 * **Thread Safety:**
 * All Swing operations must be called from the Event Dispatch Thread (EDT).
 * Mode state queries are thread-safe via [DispatcherModeState]'s internal synchronization.
 *
 * @since Issue #561 (SP2b.6 — Goal 10)
 * @see DispatcherModeState
 * @see HighLevelCommand
 */
class DispatcherControlPanel : JPanel() {
	/** Mode selector dropdown. */
	private val modeComboBox: JComboBox<DispatcherMode> = JComboBox(DispatcherMode.values())

	/** Active mode indicator (visual circle). */
	private val activeIndicator: JLabel = JLabel(ACTIVE_TEXT)

	/** "Why this route?" button to display rationale for last decision. */
	private val whyButton: JButton = JButton("Why this route?")

	/** The model line (R52, Issue #1587): set by [showModel], [DispatcherModelLine.NO_MODEL] until a run names one. */
	private val modelLabel: JLabel = JLabel(DispatcherModelLine.NO_MODEL)

	/**
	 * The plain (unwrapped) line of the model row, what [showModel] received: [modelText] reads it, so the label's
	 * wrapped HTML never leaves [DispatcherModelLine]'s plain line.
	 */
	private var shownModelLine: String = DispatcherModelLine.NO_MODEL

	/** The plain text of the model line, for tests and accessibility. */
	val modelText: String
		get() = shownModelLine

	/** The queue line (Issue #1624). */
	private val queueLabel: JLabel = JLabel(DispatcherDockLines.QUEUES_EMPTY)

	/** The last-cycle line (Issue #1624). */
	private val lastCycleLabel: JLabel = JLabel(DispatcherDockLines.NO_SILENT_CYCLE)

	/** The waiting trains with their last refusal (Issue #1937), one line each. */
	private val waitingLabel: JLabel = JLabel(DispatcherDockLines.NO_WAITING_TRAIN)

	/** The lines of the waiting trains, for tests and accessibility. */
	var waitingLines: List<String> = listOf(DispatcherDockLines.NO_WAITING_TRAIN)
		private set

	/** The unreachable line (Issue #1626), visible only while the LLM run cannot reach Ollama. */
	private val unreachableLabel: JLabel = JLabel("")

	/** The text of the unreachable line, empty while it is hidden; for tests and accessibility. */
	val unreachableText: String
		get() = unreachableLabel.text

	/** Whether the unreachable line is shown (Issue #1626). */
	val isUnreachableShown: Boolean
		get() = unreachableRow.isVisible

	private val unreachableRow: JPanel

	/** The text of the queue line, for tests and accessibility. */
	val queueText: String
		get() = queueLabel.text

	/** The text of the last-cycle line, for tests and accessibility. */
	val lastCycleText: String
		get() = lastCycleLabel.text

	/**
	 * The published values the queue and last-cycle lines show (Issue #1624); `null` shows the empty states. Set by
	 * [DispatcherDockRefresher]; a test sets fixed values and calls [refreshDockLines] directly.
	 */
	var dockSource: (() -> DispatcherDockValues)? = null

	/** Holds the last decision's rationale for display on button click. */
	private var lastDecisionRationale: List<String> = emptyList()

	/**
	 * Whether the run wired a dispatcher. Without one the indicator reads "No dispatcher" in grey, whatever the mode,
	 * and the mode box and "Why this route?" are disabled (Issue #1990). A replaced context resets it to `true`.
	 * EDT only.
	 */
	var hasDispatcher: Boolean = true
		set(value) {
			field = value
			activeIndicator.text = if (value) ACTIVE_TEXT else NO_DISPATCHER_TEXT
			if (!value) activeIndicator.foreground = Color.GRAY
			enableControls()
		}

	/**
	 * The [DispatcherModeState] instance currently wired to this panel, or `null`.
	 *
	 * Setting this property:
	 * - Synchronises the combo box to the new state's effective mode
	 * - Disables controls if state is null
	 *
	 * Note: this is a one-time sync taken when the property is assigned, not a live
	 * subscription — [DispatcherModeState] lives in commonMain and has no event-firing
	 * capability (java.beans PropertyChange types are JVM-only and cannot appear there).
	 * External mode changes made through [DispatcherModeState.setOverride] are only
	 * reflected here the next time [modeState] is (re-)assigned.
	 *
	 * Must be set from the EDT.
	 */
	var modeState: DispatcherModeState? = null
		set(value) {
			field = value

			if (value != null) {
				syncUiToMode(value.getEffectiveMode())
			} else {
				activeIndicator.foreground = Color.GRAY
			}
			enableControls()
		}

	/** The mode box and "Why this route?" act only on a wired mode state of a run with a dispatcher. */
	private fun enableControls() {
		val usable = hasDispatcher && modeState != null
		modeComboBox.isEnabled = usable
		whyButton.isEnabled = usable
	}

	/**
	 * Optional callback invoked when the user selects a new mode from the combo box.
	 *
	 * The callback receives the selected [DispatcherMode] and is responsible for
	 * updating the [modeState] override via [DispatcherModeState.setOverride].
	 *
	 * Not called when the mode changes programmatically (i.e. when [modeState] is
	 * (re-)assigned and the combo box is synced to the new state).
	 */
	var onModeChanged: ((DispatcherMode) -> Unit)? = null

	/**
	 * Optional callback invoked when the user clicks the "Why this route?" button.
	 *
	 * Called with the [lastDecisionRationale] list to allow the UI to display it.
	 * Typically opens a dialog or updates a status display with the rationale text.
	 */
	var onRationale: ((List<String>) -> Unit)? = null

	/** The SEMI_AUTO rows (Issue #1619): Approve and Reject per row, never a modal dialog. */
	val semiAutoRows = SemiAutoRowsPanel()

	/** Flag to suppress recursive combo box → state → combo box feedback loops. */
	private var updatingFromState = false

	init {
		layout = BoxLayout(this, BoxLayout.PAGE_AXIS)
		border = BorderFactory.createEtchedBorder()
		isOpaque = true

		// Two rows, no fixed size: the panel lives in the narrow side dock (Issue #1421). The former
		// fixed 400x50 size and single FlowLayout row cut the controls off there.
		// Row 1: mode selector + indicator
		val headerPanel = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4))
		headerPanel.isOpaque = false
		val buttonRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4))
		buttonRow.isOpaque = false

		// Label
		val label = JLabel("Mode:")
		headerPanel.add(label)

		// Mode combo box
		modeComboBox.isEditable = false
		modeComboBox.isEnabled = false
		modeComboBox.addActionListener { _ ->
			if (!updatingFromState) {
				val selected = modeComboBox.selectedItem as? DispatcherMode
				if (selected != null) {
					// Immediate visual feedback: the indicator color must reflect the
					// operator's selection right away, not only on the next modeState sync
					// (DispatcherModeState has no event-firing — see class KDoc).
					updateIndicator(selected)
					onModeChanged?.invoke(selected)
				}
			}
		}
		headerPanel.add(modeComboBox)

		// "Why this route?" button
		whyButton.isEnabled = false
		whyButton.addActionListener {
			onRationale?.invoke(lastDecisionRationale)
		}
		buttonRow.add(whyButton)

		// Active indicator (disabled by default, matches modeState == null)
		activeIndicator.foreground = Color.GRAY
		headerPanel.add(activeIndicator)

		val modelRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4))
		modelRow.isOpaque = false
		modelRow.add(modelLabel)
		modelLabel.toolTipText = modelLabel.text

		add(headerPanel)
		add(buttonRow)
		add(modelRow)
		add(lineRow(queueLabel))
		add(lineRow(lastCycleLabel))
		unreachableRow = lineRow(unreachableLabel).also { it.isVisible = false }
		add(unreachableRow)
		add(semiAutoRows)
		// Last: its height changes with the number of waiting trains, and Approve and Reject must not move.
		add(lineRow(waitingLabel))
	}

	/** One text row of the dock line, its full text also in the tooltip. */
	private fun lineRow(label: JLabel): JPanel {
		label.toolTipText = label.text
		return JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
			isOpaque = false
			add(label)
		}
	}

	/**
	 * Shows the values of [dockSource] on the queue and last-cycle lines (Issue #1624), or their empty states when no
	 * source is set. Reads only the source's published values.
	 *
	 * Must be called from the EDT.
	 */
	fun refreshDockLines() {
		val values = dockSource?.invoke()
		show(queueLabel, DispatcherDockLines.queueLine(values?.queues))
		show(lastCycleLabel, DispatcherDockLines.lastCycleLine(values?.lastSilentCycle))
		showWaiting(if (values == null) emptyList() else values.waitingTrains, values?.atRunEnd == true)
		val unreachable = DispatcherDockLines.unreachableLine(values?.reachability)
		show(unreachableLabel, unreachable.orEmpty())
		if (unreachableRow.isVisible != (unreachable != null)) unreachableRow.isVisible = unreachable != null
	}

	private fun showWaiting(
		waiting: List<WaitingTrain>?,
		atRunEnd: Boolean
	) {
		val lines = DispatcherDockLines.waitingLines(waiting)
		waitingLines = if (atRunEnd && waiting != null) listOf(DispatcherDockLines.AT_RUN_END) + lines else lines
		val text = MODEL_LINE_TAG + waitingLines.joinToString("<br>") { htmlEscaped(it) } + MODEL_LINE_END
		if (waitingLabel.text != text) waitingLabel.text = text
		val details =
			DispatcherDockLines.waitingDetails(waiting).joinToString("<br>", TOOLTIP_TAG, MODEL_LINE_END) { htmlEscaped(it) }
		if (waitingLabel.toolTipText != details) waitingLabel.toolTipText = details
	}

	private fun show(
		label: JLabel,
		text: String
	) {
		if (label.text == text) return
		label.text = text
		label.toolTipText = text
	}

	/**
	 * Shows [line] as the model line (R52, Issue #1587); [DispatcherModelLine] builds it.
	 *
	 * The label keeps the row's [FlowLayout] width within the side dock (fix round 2 of Issue #1587): the text is set
	 * HTML-wrapped at [MODEL_TEXT_WIDTH] points, so a long line takes a second row instead of pushing its
	 * [SideDock.DOCK_WIDTH]-wide panel wider than the dock, and the tooltip keeps the whole plain line as before.
	 *
	 * Must be called from the EDT.
	 */
	fun showModel(line: String) {
		shownModelLine = line
		modelLabel.text = MODEL_LINE_TAG + htmlEscaped(line) + MODEL_LINE_END
		modelLabel.toolTipText = line
	}

	/**
	 * Updates the UI to reflect a new effective mode.
	 *
	 * Called when [modeState] is (re-)assigned. Updates the combo box selection and
	 * visual indicator color.
	 *
	 * Must be called from the EDT.
	 */
	private fun syncUiToMode(mode: DispatcherMode) {
		updatingFromState = true
		try {
			modeComboBox.selectedItem = mode
			updateIndicator(mode)
		} finally {
			updatingFromState = false
		}
	}

	/**
	 * Sets the active-mode indicator color for [mode]. Shared by [syncUiToMode]
	 * (programmatic mode sync) and the combo-box action listener (operator
	 * selection) so the indicator never goes stale on user input.
	 *
	 * Must be called from the EDT.
	 */
	private fun updateIndicator(mode: DispatcherMode) {
		if (!hasDispatcher) return
		activeIndicator.foreground =
			when (mode) {
				DispatcherMode.AUTO -> Color.GREEN
				DispatcherMode.SEMI_AUTO -> Color.ORANGE
				DispatcherMode.MANUAL -> Color.RED
			}
	}

	/**
	 * Updates the last decision's rationale from the dispatcher.
	 *
	 * Call this method when a [HighLevelCommand] is applied by the dispatcher. A command carries no
	 * rationale: the decision-side rationale list retired with the decision type (Issue #1634), and no
	 * production dispatcher ever filled it, so the stored rationale is empty, as the
	 * "Why this route?" button has always shown it.
	 *
	 * Must be called from the EDT.
	 */
	fun updateDecisionRationale() {
		lastDecisionRationale = emptyList()
	}

	/**
	 * Clears the stored decision rationale (e.g. when a simulation stops).
	 *
	 * Must be called from the EDT.
	 */
	fun clearRationale() {
		lastDecisionRationale = emptyList()
	}

	companion object {
		private const val ACTIVE_TEXT = "● Active"
		private const val NO_DISPATCHER_TEXT = "● No dispatcher"

		/**
		 * The width the wrapped model line may take, in pixels: the dock width ([SideDock.DOCK_WIDTH]) minus the
		 * margins the row's FlowLayout and the label's insets keep between them, so the wrapped line stays within the
		 * one 320-px row the dock gives the panel (fix round 2 of Issue #1587).
		 */
		private const val MODEL_TEXT_WIDTH: Int = SideDock.DOCK_WIDTH - 20

		/** The HTML wrapper of the model line ([showModel]): a fixed-width div, so a long line wraps. */
		private const val MODEL_LINE_TAG: String = "<html><div style='width:$MODEL_TEXT_WIDTH'>"

		/** The HTML wrapper of the tooltip of the waiting trains (Issue #1937). */
		private const val TOOLTIP_TAG: String = "<html><div style='width:500'>"

		/** The HTML wrapper's end. */
		private const val MODEL_LINE_END: String = "</div></html>"
	}
}
