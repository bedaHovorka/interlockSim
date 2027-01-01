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

import javax.swing.JScrollPane
import javax.swing.JTextArea

private const val TEXT_COLUMNS = 60

/**
 * The body of a dialog with several lines of [text]: read-only, wrapped at words, from the top, [rows] high. It
 * scrolls, so a long text does not push the buttons off the screen.
 */
internal fun multiLineText(
	text: String,
	rows: Int
): JScrollPane =
	JScrollPane(
		JTextArea(text, rows, TEXT_COLUMNS).apply {
			isEditable = false
			lineWrap = true
			wrapStyleWord = true
			caretPosition = 0
		}
	)
