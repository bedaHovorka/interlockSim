/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

/** The JVM reports through the log event of [logErrorStop] alone: Logback has it, and the FATAL capture counts it. */
internal actual fun reportErrorStop(error: Throwable) {
	// Nothing beside the log event.
}
