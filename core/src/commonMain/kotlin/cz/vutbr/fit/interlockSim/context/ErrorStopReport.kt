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

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Reports the error that [DefaultSimulationContext.errorStop] stops a run with (Issue #1625 review): logs it, so the
 * JVM run's FATAL capture counts the event, and hands it to [reportErrorStop], so a run whose logging is off still
 * shows the diagnostic.
 */
internal fun logErrorStop(error: Throwable) {
	logger.error(error) { "The run is stopped by an error: $error" }
	reportErrorStop(error)
}

/**
 * The platform's own report of an `errorStop` error, beside the log event of [logErrorStop]: nothing on the JVM, where
 * Logback has the event; the stack trace on stderr on native, where `:fast-sim` turns logging off unless `--debug`.
 */
internal expect fun reportErrorStop(error: Throwable)
