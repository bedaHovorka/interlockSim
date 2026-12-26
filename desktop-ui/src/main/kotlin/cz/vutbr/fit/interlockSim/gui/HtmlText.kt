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

/**
 * Escapes [text] for a Swing label's HTML wrapper: the ampersand and the angle brackets, so a name the LLM supplied
 * is shown as written and never read as markup.
 */
internal fun htmlEscaped(text: String): String =
	text
		.replace("&", "&amp;")
		.replace("<", "&lt;")
		.replace(">", "&gt;")

/** [text] escaped and wrapped in a fixed-width HTML div of [width] points, so a long line wraps in a label. */
internal fun htmlWrapped(
	text: String,
	width: Int
): String = "<html><div style='width:$width'>" + htmlEscaped(text) + "</div></html>"
