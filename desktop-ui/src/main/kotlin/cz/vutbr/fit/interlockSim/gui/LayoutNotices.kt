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

import cz.vutbr.fit.interlockSim.context.Context
import cz.vutbr.fit.interlockSim.context.entrySignalFindings
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import io.github.oshai.kotlinlogging.KotlinLogging
import java.awt.Component
import javax.swing.JOptionPane
import javax.swing.JScrollPane
import javax.swing.JTextArea

private val logger = KotlinLogging.logger {}

private const val TEXT_ROWS = 14
private const val TEXT_COLUMNS = 60

/** The kind of a [CollisionWarning.RunNotice] about the layout itself, not about a train. */
internal const val LAYOUT_NOTICE_KIND: String = "LAYOUT"

/** An entry of the Warnings tab about the layout (Issue #1955), at the start of the run. */
internal fun layoutNotice(text: String): CollisionWarning.RunNotice =
	CollisionWarning.RunNotice(trainId = null, author = null, kind = LAYOUT_NOTICE_KIND, text = text, time = 0.0)

/** How long the status bar shows a [layoutNoticeSummary]. */
internal const val LAYOUT_NOTICE_MILLIS: Long = 10_000

/** The one line of the status bar for [notices]: the first one, and how many more the Warnings tab has. */
internal fun layoutNoticeSummary(notices: List<String>): String =
	"⚠ ${notices.first()}" + if (notices.size > 1) " (${notices.size - 1} more in the Warnings tab)" else ""

/** The texts of [entrySignalFindings] (Issue #1956). A check that fails says so and blocks nothing. */
internal fun entrySignalNotices(context: Context<*, *>): List<String> =
	try {
		entrySignalFindings(context).map { it.text }
	} catch (e: Exception) {
		logger.warn(e) { "The check for entry signals failed" }
		listOf("The line ends could not be checked for entry signals.")
	}

/** The text of [showNoDispatcherDialog]. The 180 s is `Train.OWNERSHIP_CONFLICT_ERROR_HORIZON_SECONDS` (internal to
 * `:core`, so the number is duplicated here; keep the two in step). */
internal fun noDispatcherText(reasons: List<String>): String =
	"No dispatcher will set routes in this run. The reasons:\n\n" +
		reasons.joinToString("\n") { "- $it" } +
		"\n\nThe simulation starts. Each train gets a route only to the first signal.\n" +
		"A train that waits there for 180 simulated seconds ends the run."

/** Tells the user, before the run starts, that a layout from a file runs without a dispatcher. EDT only, modal. */
internal fun showNoDispatcherDialog(
	owner: Component,
	reasons: List<String>
) {
	val text =
		JTextArea(noDispatcherText(reasons), TEXT_ROWS, TEXT_COLUMNS).apply {
			isEditable = false
			lineWrap = true
			wrapStyleWord = true
			caretPosition = 0
		}
	// Scrolls: a layout with many InOuts gives one reason per pair, and the button must stay on the screen.
	JOptionPane.showMessageDialog(owner, JScrollPane(text), "No Dispatcher", JOptionPane.WARNING_MESSAGE)
}
