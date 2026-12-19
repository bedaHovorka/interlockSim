/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

/**
 * The text form of a route id (Issue #1469, ruling R1 (c)): the kernel keeps a `Long`, the ports show
 * `R<n>`. No kernel type carries the string.
 */
internal object RouteIds {
	private val PATTERN = Regex("R[1-9][0-9]*")

	/** `R<seq>`. */
	fun format(seq: Long): String = "R$seq"

	/** The kernel id of [id], or `null` unless [id] is `R` followed by a positive number without a leading 0. */
	fun parse(id: String): Long? = if (PATTERN.matches(id)) id.substring(1).toLongOrNull() else null
}
