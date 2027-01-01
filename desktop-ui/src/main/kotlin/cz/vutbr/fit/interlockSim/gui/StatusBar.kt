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

import cz.vutbr.fit.interlockSim.PROGRAM_NAME
import cz.vutbr.fit.interlockSim.context.ContextChangeListener
import cz.vutbr.fit.interlockSim.dispatcher.PacingSimulationController
import cz.vutbr.fit.interlockSim.exceptions.requireValidState
import cz.vutbr.fit.interlockSim.gui.GuiConstants.WARNING_BADGE_COLOR
import cz.vutbr.fit.interlockSim.gui.StatusBarColors.PAUSED_BADGE_COLOR
import cz.vutbr.fit.interlockSim.objects.core.ContextChangeEvent
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionListener
import java.util.Locale
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.abs

/**
 * Status bar for displaying context information and mouse motion status.
 *
 * Implemented as a [JPanel] containing these labels:
 * - [statusLabel] (CENTER): shows context property-change messages and mouse-position info.
 * - [pausedLabel] (EAST, leftmost): shows "[PAUSED]" when the simulation is paused; hidden
 *   otherwise. Written only from EDT via [setPaused].
 * - [warningLabel] (EAST, second): shows "⚠ WARNING" in red when at least one CRITICAL
 *   collision warning is unacknowledged; hidden otherwise. Written only from EDT via
 *   [setWarningIndicator].
 * - [starvedLabel] (EAST, third): shows "⚠ RAILWAY STARVED" in red when the run that just ended
 *   achieved nothing on the railway; hidden otherwise. Written only from EDT via
 *   [setStarvedIndicator].
 * - [speedLabel] (EAST, fourth): shows the current simulation speed multiplier when it
 *   differs from 1.0x; hidden at default speed. Written only from EDT via [updateSpeedIndicator].
 * - [pacingLabel] (EAST, rightmost, beside the speed): the rate the dispatcher paces an LLM run at while it is below
 *   the user's speed (Issue #1618); hidden otherwise. Written only from EDT via [updatePacingIndicator].
 *
 * Separating the labels avoids the conflict where simulation-thread property-change callbacks
 * (via [ContextChangeListener]) would otherwise overwrite the speed/pause indicator text.
 */
class StatusBar :
	JPanel(),
	ContextChangeListener {
	private val statusLabel = JLabel()
	private val pausedLabel = JLabel().apply { isVisible = false }
	private val warningLabel = JLabel().apply { isVisible = false }
	private val starvedLabel = JLabel().apply { isVisible = false }
	private val speedLabel = JLabel().apply { isVisible = false }
	private val pacingLabel = JLabel().apply { isVisible = false }

	private val mouseListener =
		object : MouseMotionListener {
			override fun mouseDragged(e: MouseEvent) {
				// Not used
			}

			override fun mouseMoved(e: MouseEvent) {
				val source = e.source
				requireValidState(source is StatusProducer) { "Source must be a StatusProducer" }
				val status = source.getStatus(e)
				text = status
			}
		}

	/** Delegates to [statusLabel], providing a backward-compatible text property. */
	var text: String
		get() = statusLabel.text ?: ""
		set(value) {
			statusLabel.text = value
		}

	init {
		layout = BorderLayout()
		add(statusLabel, BorderLayout.CENTER)
		// East panel: pausedLabel (left) + warningLabel + starvedLabel + speedLabel (right).
		val eastPanel = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0))
		eastPanel.isOpaque = false
		eastPanel.add(pausedLabel)
		eastPanel.add(warningLabel)
		eastPanel.add(starvedLabel)
		eastPanel.add(speedLabel)
		eastPanel.add(pacingLabel)
		add(eastPanel, BorderLayout.EAST)
		preferredSize = Dimension(100, 25)
		text = "Welcome to " + PROGRAM_NAME
	}

	private fun checkComponent(producer: StatusProducer): Component {
		requireValidState(producer is Component) { "StatusProducer must be a Component" }
		return producer as Component
	}

	fun registerProducer(producer: StatusProducer) {
		val producerComponent = checkComponent(producer)
		producerComponent.addMouseMotionListener(mouseListener)
	}

	fun unregisterProducer(producer: StatusProducer) {
		val producerComponent = checkComponent(producer)
		producerComponent.removeMouseMotionListener(mouseListener)
	}

	override fun propertyChange(event: ContextChangeEvent) {
		val newValue = event.newValue ?: return
		val newText = withoutBlockInternals(newValue.toString())
		if (SwingUtilities.isEventDispatchThread()) {
			text = newText
		} else {
			SwingUtilities.invokeLater { text = newText }
		}
	}

	/** The running [showTemporaryMessage]: its timer, its text and the text to bring back. */
	private var temporaryTimer: javax.swing.Timer? = null
	private var temporaryText: String? = null
	private var textBeforeMessage: String = ""

	/**
	 * Shows a temporary message in the status bar.
	 * The message will be displayed for the specified duration, then the text before it comes back, unless another
	 * text took its place. A second message replaces the first one and its timer.
	 *
	 * @param message The message to display
	 * @param durationMs Duration in milliseconds (default: 3000ms = 3 seconds)
	 */
	fun showTemporaryMessage(
		message: String,
		durationMs: Long = 3000
	) {
		val replacesMessage = temporaryTimer?.isRunning == true && text == temporaryText
		temporaryTimer?.stop()
		if (!replacesMessage) textBeforeMessage = text
		temporaryText = message
		text = message

		// Use Swing Timer to restore original text after duration
		val timer =
			javax.swing.Timer(durationMs.toInt()) {
				if (text == message) text = textBeforeMessage
			}
		timer.isRepeats = false
		timer.start()
		temporaryTimer = timer
	}

	/** Ends a running [showTemporaryMessage] now and brings the text before it back. */
	fun clearTemporaryMessage() {
		if (temporaryTimer?.isRunning != true) return
		temporaryTimer?.stop()
		if (text == temporaryText) text = textBeforeMessage
	}

	/**
	 * Updates the speed indicator in [speedLabel] (separate from [statusLabel]).
	 *
	 * When [multiplier] differs from 1.0x, [speedLabel] shows "Speed: X.Xx" and becomes
	 * visible. At default speed (1.0x) the label is hidden and its text is cleared so
	 * no stale speed string is shown if the status bar later becomes visible again.
	 *
	 * This method is EDT-safe: it executes synchronously when already on the EDT (so
	 * [SimulationController.stop] on the EDT takes effect before subsequent mode-switch
	 * calls), and uses [SwingUtilities.invokeLater] when called from a background thread.
	 *
	 * @param multiplier Current speed multiplier from [SimulationRunner]
	 */
	fun updateSpeedIndicator(multiplier: Double) {
		if (SwingUtilities.isEventDispatchThread()) {
			applySpeedIndicator(multiplier)
		} else {
			SwingUtilities.invokeLater { applySpeedIndicator(multiplier) }
		}
	}

	private fun applySpeedIndicator(multiplier: Double) {
		if (abs(multiplier - DEFAULT_SPEED) > SPEED_EPSILON) {
			speedLabel.text = String.format(Locale.ROOT, "Speed: %.1fx", multiplier)
			speedLabel.isVisible = true
		} else {
			speedLabel.text = ""
			speedLabel.isVisible = false
		}
	}

	/**
	 * Shows the R10 pacing of an LLM run (Issue #1618) beside the user's speed: "paced 0.4x by dispatcher", or "paced at
	 * minimum 0.1x by dispatcher" at the minimum, with a tooltip naming the p95 cycle latency it follows. Hidden when
	 * [pacing] is `null` (no LLM run, or the run ended), when no latency was published yet, and when the paced rate is
	 * not below the user's speed. Never touches the user's speed or its indicator. EDT only.
	 */
	fun updatePacingIndicator(pacing: PacingSimulationController?) {
		val paced = pacing?.pacing?.pacedRate
		if (pacing == null || paced == null || paced >= pacing.currentSpeedMultiplier() - SPEED_EPSILON) {
			pacingLabel.text = ""
			pacingLabel.toolTipText = null
			pacingLabel.isVisible = false
			return
		}
		val minimum = pacing.pacing.minimumSpeed
		pacingLabel.text =
			if (paced <= minimum + SPEED_EPSILON) {
				"paced at minimum ${rateText(minimum)}x by dispatcher"
			} else {
				"paced ${rateText(paced)}x by dispatcher"
			}
		pacingLabel.toolTipText =
			pacing.pacing.followedP95Seconds?.let {
				"Follows the dispatcher's p95 cycle latency of ${String.format(Locale.ROOT, "%.1f", it)} s"
			}
		pacingLabel.isVisible = true
	}

	/** Returns `true` when the pacing indicator label is currently visible (Issue #1618). */
	internal fun isPacingIndicatorVisible(): Boolean = pacingLabel.isVisible

	/** Returns the pacing indicator text, or an empty string when hidden (Issue #1618). */
	internal fun pacingIndicatorText(): String = pacingLabel.text ?: ""

	/** Returns the pacing indicator tooltip, or an empty string (Issue #1618). */
	internal fun pacingIndicatorToolTip(): String = pacingLabel.toolTipText ?: ""

	/** Returns `true` when the speed indicator label is currently visible. */
	internal fun isSpeedIndicatorVisible(): Boolean = speedLabel.isVisible

	/** Returns the current speed indicator text, or an empty string when hidden. */
	internal fun speedIndicatorText(): String = speedLabel.text ?: ""

	/**
	 * Shows or hides the "[PAUSED]" indicator in [pausedLabel].
	 *
	 * When [paused] is `true`, [pausedLabel] shows "[PAUSED]" in [PAUSED_BADGE_COLOR]
	 * and becomes visible. When `false`, the label text is cleared and hidden.
	 *
	 * This method is EDT-safe: it executes synchronously when already on the EDT and
	 * uses [SwingUtilities.invokeLater] when called from a background thread.
	 *
	 * @param paused Current paused state from [SimulationRunner]
	 */
	fun setPaused(paused: Boolean) {
		if (SwingUtilities.isEventDispatchThread()) {
			applyPausedIndicator(paused)
		} else {
			SwingUtilities.invokeLater { applyPausedIndicator(paused) }
		}
	}

	private fun applyPausedIndicator(paused: Boolean) {
		pausedLabel.text = if (paused) "[PAUSED]" else ""
		pausedLabel.isVisible = paused
		pausedLabel.foreground = PAUSED_BADGE_COLOR
	}

	/** Returns `true` when the paused indicator label is currently visible. */
	internal fun isPausedIndicatorVisible(): Boolean = pausedLabel.isVisible

	/** Returns the current paused indicator text, or an empty string when hidden. */
	internal fun pausedIndicatorText(): String = pausedLabel.text ?: ""

	/** Returns the current paused indicator foreground color. */
	internal fun pausedIndicatorForeground(): Color = pausedLabel.foreground

	/**
	 * Shows or hides the "⚠ WARNING" indicator in [warningLabel].
	 *
	 * When [hasCritical] is `true`, [warningLabel] shows "⚠ WARNING" in
	 * [WARNING_BADGE_COLOR] (red) and becomes visible.  When `false`, the label text is
	 * cleared and hidden.
	 *
	 * This method is EDT-safe: it executes synchronously when already on the EDT and
	 * uses [SwingUtilities.invokeLater] when called from a background thread.
	 *
	 * @param hasCritical Whether at least one CRITICAL collision warning is unacknowledged.
	 * @since Issue #616 (Goal 3 SP6)
	 */
	fun setWarningIndicator(hasCritical: Boolean) {
		if (SwingUtilities.isEventDispatchThread()) {
			applyWarningIndicator(hasCritical)
		} else {
			SwingUtilities.invokeLater { applyWarningIndicator(hasCritical) }
		}
	}

	private fun applyWarningIndicator(hasCritical: Boolean) {
		warningLabel.text = if (hasCritical) "⚠ WARNING" else ""
		warningLabel.isVisible = hasCritical
		warningLabel.foreground = WARNING_BADGE_COLOR
	}

	/** Returns `true` when the warning indicator label is currently visible. */
	internal fun isWarningIndicatorVisible(): Boolean = warningLabel.isVisible

	/** Returns the current warning indicator text, or an empty string when hidden. */
	internal fun warningIndicatorText(): String = warningLabel.text ?: ""

	/**
	 * Shows or hides the "⚠ RAILWAY STARVED" indicator in [starvedLabel].
	 *
	 * ## Why this exists (Issue #930)
	 *
	 * The GUI had no run-quality signal of any kind. Everything the headless arm computes about a
	 * run — the actionable-tick rate, the railway outcome, the stall diagnostics — reached the GUI
	 * user only through the log file. A run in which no train completed a journey looked exactly
	 * like a healthy one, and was recorded as one.
	 *
	 * This is deliberately a persistent label rather than [showTemporaryMessage]: a verdict about
	 * the run that just ended must still be on screen when the user looks up.
	 *
	 * @param starved Whether the run that just ended was recorded as
	 *   [cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause.STARVED].
	 * @since Issue #930 (Wave 3 — GUI starvation flag)
	 */
	fun setStarvedIndicator(starved: Boolean) {
		if (SwingUtilities.isEventDispatchThread()) {
			applyStarvedIndicator(starved)
		} else {
			SwingUtilities.invokeLater { applyStarvedIndicator(starved) }
		}
	}

	private fun applyStarvedIndicator(starved: Boolean) {
		starvedLabel.text = if (starved) STARVED_BADGE_TEXT else ""
		starvedLabel.isVisible = starved
		starvedLabel.foreground = WARNING_BADGE_COLOR
	}

	/** Returns `true` when the starved indicator label is currently visible. */
	internal fun isStarvedIndicatorVisible(): Boolean = starvedLabel.isVisible

	/** Returns the current starved indicator text, or an empty string when hidden. */
	internal fun starvedIndicatorText(): String = starvedLabel.text ?: ""

	companion object {
		/** A rate with at most two decimals and no trailing zeros: 0.4, 0.12, 2 (Issue #1618). */
		private fun rateText(rate: Double): String = String.format(Locale.ROOT, "%.2f", rate).trimEnd('0').trimEnd('.')

		private const val BLOCK_TEXT_START = "DynamicTrackBlock["

		/**
		 * [message] with the debug text of each track block replaced by "track block" (#1990). Only the status bar
		 * does this: the report text itself also feeds the log and the timeline.
		 */
		private fun withoutBlockInternals(message: String): String {
			var text = message
			while (true) {
				val start = text.indexOf(BLOCK_TEXT_START)
				if (start < 0) return text
				text = text.replaceRange(start, closingBracketEnd(text, start + BLOCK_TEXT_START.length), "track block")
			}
		}

		/** The index after the bracket that closes the one before [from]; the length of [text] when none does. */
		private fun closingBracketEnd(
			text: String,
			from: Int
		): Int {
			var depth = 1
			var index = from
			while (index < text.length && depth > 0) {
				if (text[index] == '[') depth++
				if (text[index] == ']') depth--
				index++
			}
			return index
		}

		/** Text of the starved-run badge (Issue #930). */
		internal const val STARVED_BADGE_TEXT = "⚠ RAILWAY STARVED"

		private const val DEFAULT_SPEED = 1.0
		private const val SPEED_EPSILON = 0.001
	}
}
