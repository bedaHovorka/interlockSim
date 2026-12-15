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

import cz.vutbr.fit.interlockSim.sim.DispatchDecision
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
 * └──────────────────────────────┘
 * ```
 * Rows without a fixed size, so the panel fits the side dock of [Frame] (Issue #1421). The model row (owner ruling
 * R52, Issue #1587) names the model of an LLM run from its start, HTML-wrapped at [MODEL_TEXT_WIDTH] so its text
 * cannot push the panel past the dock; see [DispatcherModelLine].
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
 * [onModeChanged]. When a decision arrives in SEMI_AUTO mode, the sim thread calls the
 * [cz.vutbr.fit.interlockSim.sim.SemiAutoApprovalGateway] approver (wired by
 * [cz.vutbr.fit.interlockSim.gui.SimulationRunWiring.wireDispatcherControlPanel] on sim start) which
 * shows a [SemiAutoApprovalDialog] to the operator. The operator clicks Approve or Dismiss
 * before the simulation resumes (Issue #806, SP2b.6 follow-up).
 *
 * **Thread Safety:**
 * All Swing operations must be called from the Event Dispatch Thread (EDT).
 * Mode state queries are thread-safe via [DispatcherModeState]'s internal synchronization.
 *
 * @since Issue #561 (SP2b.6 — Goal 10)
 * @see DispatcherModeState
 * @see DispatchDecision
 */
class DispatcherControlPanel : JPanel() {
	/** Mode selector dropdown. */
	private val modeComboBox: JComboBox<DispatcherMode> = JComboBox(DispatcherMode.values())

	/** Active mode indicator (visual circle). */
	private val activeIndicator: JLabel = JLabel("● Active")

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

	/** Holds the last decision's rationale for display on button click. */
	private var lastDecisionRationale: List<String> = emptyList()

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
				modeComboBox.isEnabled = true
				whyButton.isEnabled = true
			} else {
				// When value is null: disable controls
				modeComboBox.isEnabled = false
				whyButton.isEnabled = false
				activeIndicator.foreground = Color.GRAY
			}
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

		add(headerPanel)
		add(buttonRow)
		add(modelRow)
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

	/** Escapes [text] for the label's HTML wrapper: the ampersand and the angle brackets. */
	private fun htmlEscaped(text: String): String =
		text
			.replace("&", "&amp;")
			.replace("<", "&lt;")
			.replace(">", "&gt;")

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
	 * Call this method when a new [DispatchDecision] is applied by the dispatcher.
	 * The rationale is stored for later display when the user clicks the
	 * "Why this route?" button.
	 *
	 * Must be called from the EDT.
	 *
	 * @param decision The decision returned by the dispatcher
	 */
	fun updateDecisionRationale(decision: DispatchDecision) {
		lastDecisionRationale = decision.rationale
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
		/**
		 * The width the wrapped model line may take, in pixels: the dock width ([SideDock.DOCK_WIDTH]) minus the
		 * margins the row's FlowLayout and the label's insets keep between them, so the wrapped line stays within the
		 * one 320-px row the dock gives the panel (fix round 2 of Issue #1587).
		 */
		private const val MODEL_TEXT_WIDTH: Int = SideDock.DOCK_WIDTH - 20

		/** The HTML wrapper of the model line ([showModel]): a fixed-width div, so a long line wraps. */
		private const val MODEL_LINE_TAG: String = "<html><div style='width:$MODEL_TEXT_WIDTH'>"

		/** The HTML wrapper's end. */
		private const val MODEL_LINE_END: String = "</div></html>"
	}
}
