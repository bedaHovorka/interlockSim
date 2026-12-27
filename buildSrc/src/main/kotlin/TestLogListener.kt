import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File
import java.io.PrintWriter

/**
 * Writes one line per test to [logFile] and one total line per task to the console (Issue #1823).
 *
 * The console names only failed tests, so this file is the record of the passed and skipped ones. For
 * `:core:linuxX64Test` it is the only record, because the XML and HTML reports of that task are off.
 *
 * Every line is flushed: a run that is killed or times out keeps the tests that finished. The start line of
 * each class names the class that hangs. With parallel test JVMs the lines of several classes mix, so every
 * test line carries its class name.
 *
 * A write that fails (a full disk, for example), a file that does not close cleanly, or a log directory
 * that cannot be created fails the build with the log path. A hard abort (a killed worker, a canceled
 * build) can end the log without its totals line; the per-test lines survive through the per-line flush.
 */
class TestLogListener(
	private val taskPath: String,
	private val resolveLogFile: () -> File,
	private val logger: Logger,
	private val openLogWriter: (File) -> PrintWriter = { it.printWriter() },
) : TestListener {
	private var writer: PrintWriter? = null
	private var logFilePath: String = ""

	@Synchronized
	override fun beforeSuite(suite: TestDescriptor) {
		if (suite.parent == null) {
			val logFile = resolveLogFile()
			val parent = logFile.parentFile
			if (parent != null && !parent.mkdirs() && !parent.isDirectory) {
				throw GradleException("Could not create the parent directory of the test log file: ${logFile.path}")
			}
			writer = openLogWriter(logFile)
			logFilePath = logFile.path
		} else if (suite.className != null && suite.parent?.className != suite.className) {
			writeLine("START   ${oneLine(suite.className)}")
		}
	}

	override fun beforeTest(testDescriptor: TestDescriptor) = Unit

	@Synchronized
	override fun afterTest(
		testDescriptor: TestDescriptor,
		result: TestResult
	) {
		val outcome =
			when (result.resultType) {
				TestResult.ResultType.SUCCESS -> "PASSED "
				TestResult.ResultType.FAILURE -> "FAILED "
				TestResult.ResultType.SKIPPED -> "SKIPPED"
			}
		val millis = result.endTime - result.startTime
		writeLine("$outcome ${oneLine(testDescriptor.className)} > ${oneLine(testDescriptor.displayName)} ($millis ms)")
		result.exceptions.forEach { writeLine(it.stackTraceToString().trimEnd().prependIndent("        ")) }
	}

	@Synchronized
	override fun afterSuite(
		suite: TestDescriptor,
		result: TestResult
	) {
		if (suite.parent != null) return
		val totals =
			"$taskPath: ${result.testCount} tests, ${result.successfulTestCount} passed, " +
				"${result.failedTestCount} failed, ${result.skippedTestCount} skipped"
		try {
			writeLine(totals)
		} catch (e: GradleException) {
			// The console total must survive a lost log file.
			logger.lifecycle(totals)
			writer?.close()
			writer = null
			throw e
		}
		logger.lifecycle(totals)
		val closing = writer
		closing?.close()
		writer = null
		if (closing != null && closing.checkError()) {
			throw GradleException("Could not fully write the test log file: $logFilePath")
		}
	}

	private fun writeLine(line: String) {
		writer?.run {
			println(line)
			flush()
			if (checkError()) throw GradleException("Could not write to the test log file: $logFilePath")
		}
	}

	private fun oneLine(text: String?): String = text.orEmpty().replace('\r', ' ').replace('\n', ' ')
}
