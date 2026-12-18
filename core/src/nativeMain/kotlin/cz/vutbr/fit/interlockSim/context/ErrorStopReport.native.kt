/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cz.vutbr.fit.interlockSim.context

import platform.posix.fflush
import platform.posix.fputs
import platform.posix.stderr

/**
 * Native prints the stack trace to stderr whatever the log level: `:fast-sim` runs with logging off unless
 * `--debug`, and an `errorStop` diagnostic must not vanish with it (Issue #1625 review).
 */
internal actual fun reportErrorStop(error: Throwable) {
	fputs(error.stackTraceToString(), stderr)
	fflush(stderr)
}
