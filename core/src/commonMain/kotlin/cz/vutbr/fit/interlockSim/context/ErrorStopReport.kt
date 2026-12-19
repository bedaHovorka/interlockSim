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
 * JVM run's FATAL capture counts the event, and writes its stack trace to the platform's [errorStopSink], so a run
 * whose logging is off still shows the diagnostic.
 */
internal fun logErrorStop(error: Throwable) {
	logger.error(error) { "The run is stopped by an error: $error" }
	errorStopSink()?.invoke(error.stackTraceToString())
}

/**
 * The platform's own sink for an `errorStop` stack trace, beside the log event of [logErrorStop]: `null` on the JVM,
 * where Logback has the event; stderr on native, where `:fast-sim` turns logging off unless `--debug`.
 */
internal expect fun errorStopSink(): ((String) -> Unit)?
