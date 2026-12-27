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
 */
class TestLogListener(
	private val taskPath: String,
	private val logFile: File,
	private val logger: Logger
) : TestListener {
	private var writer: PrintWriter? = null

	@Synchronized
	override fun beforeSuite(suite: TestDescriptor) {
		if (suite.parent == null) {
			logFile.parentFile.mkdirs()
			writer = logFile.printWriter()
		} else if (suite.className != null && suite.parent?.className != suite.className) {
			writeLine("START   ${suite.className}")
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
		writeLine("$outcome ${testDescriptor.className} > ${testDescriptor.displayName} ($millis ms)")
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
		writeLine(totals)
		writer?.close()
		writer = null
		logger.lifecycle(totals)
	}

	private fun writeLine(line: String) {
		writer?.run {
			println(line)
			flush()
		}
	}
}
