/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cz.vutbr.fit.interlockSim.context

import assertk.assertThat
import assertk.assertions.contains
import cz.vutbr.fit.interlockSim.util.deleteFile
import cz.vutbr.fit.interlockSim.util.readTextFile
import cz.vutbr.fit.interlockSim.util.tempDirectory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import platform.posix.O_CREAT
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.STDERR_FILENO
import platform.posix.close
import platform.posix.dup
import platform.posix.dup2
import platform.posix.fflush
import platform.posix.getpid
import platform.posix.open
import platform.posix.stderr
import kotlin.test.Test

/**
 * The native diagnostic of [DefaultSimulationContext.errorStop] (Issue #1625 review): `:fast-sim` runs with logging
 * off unless `--debug`, so [logErrorStop] must still put the error's stack trace on stderr, as the
 * `printStackTrace()` it replaced did.
 */
class ErrorStopReportNativeTest {
	@Test
	fun `logErrorStop writes the stack trace to stderr with logging off`() {
		val savedLevel = KotlinLoggingConfiguration.direct.logLevel
		KotlinLoggingConfiguration.direct.logLevel = Level.OFF
		val path = "${tempDirectory()}/error-stop-stderr-${getpid()}.txt"
		try {
			val captured = captureStderr(path) { logErrorStop(IllegalStateException("native errorStop probe")) }
			assertThat(captured).contains("IllegalStateException: native errorStop probe")
		} finally {
			KotlinLoggingConfiguration.direct.logLevel = savedLevel
			deleteFile(path)
		}
	}

	/** Runs [block] with file descriptor 2 redirected to the file at [path]; returns what it wrote there. */
	private fun captureStderr(
		path: String,
		block: () -> Unit
	): String {
		fflush(stderr)
		val saved = dup(STDERR_FILENO)
		val file = open(path, O_WRONLY or O_CREAT or O_TRUNC, FILE_MODE)
		dup2(file, STDERR_FILENO)
		close(file)
		try {
			block()
		} finally {
			fflush(stderr)
			dup2(saved, STDERR_FILENO)
			close(saved)
		}
		return readTextFile(path)
	}

	private companion object {
		const val FILE_MODE = 0x180 // 0600
	}
}
