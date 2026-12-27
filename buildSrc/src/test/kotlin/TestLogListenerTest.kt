import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import org.gradle.api.GradleException
import org.gradle.api.logging.Logger
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestFailure
import org.gradle.api.tasks.testing.TestResult
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Unit tests for TestLogListener (see Issue #1823): they pin the record format of the test log
// files and cover the write-failure handling of the listener. Kept minimal — they cover our
// build tooling only, not Gradle itself. Runs via `./gradlew -p buildSrc test`.

// ---------------------------------------------------------------- fakes and helpers

private class FakeTestDescriptor(
	private val name: String,
	private val className: String?,
	private val parent: TestDescriptor? = null,
	private val displayName: String = name,
) : TestDescriptor {
	override fun getClassName(): String? = className
	override fun getDisplayName(): String = displayName
	override fun getName(): String = name
	override fun getParent(): TestDescriptor? = parent
	override fun isComposite(): Boolean = false
}

private fun rootDesc(): TestDescriptor =
	FakeTestDescriptor(name = "Gradle Test Run", className = null)

private fun executorDesc(parent: TestDescriptor = rootDesc()): TestDescriptor =
	FakeTestDescriptor(name = "Gradle Test Executor 1", className = null, parent = parent)

private fun classDesc(className: String, parent: TestDescriptor = executorDesc()): TestDescriptor =
	FakeTestDescriptor(name = className, className = className, parent = parent)

private fun testDesc(
	className: String = "cz.ExampleTest",
	parent: TestDescriptor = classDesc(className),
	displayName: String = "test name",
): TestDescriptor =
	FakeTestDescriptor(name = displayName, className = className, parent = parent, displayName = displayName)

private class FakeTestResult(
	private val resultType: TestResult.ResultType,
	private val exceptions: List<Throwable> = emptyList(),
	private val startTime: Long = 1_000L,
	private val endTime: Long = 1_042L,
	private val testCount: Long = 0,
	private val successfulTestCount: Long = 0,
	private val failedTestCount: Long = 0,
	private val skippedTestCount: Long = 0,
) : TestResult {
	override fun getResultType(): TestResult.ResultType = resultType
	override fun getEndTime(): Long = endTime
	override fun getException(): Throwable? = exceptions.firstOrNull()
	override fun getExceptions(): List<Throwable> = exceptions
	override fun getFailedTestCount(): Long = failedTestCount
	override fun getFailures(): List<TestFailure> = emptyList()
	override fun getAssumptionFailure(): TestFailure? = null
	override fun getSkippedTestCount(): Long = skippedTestCount
	override fun getStartTime(): Long = startTime
	override fun getSuccessfulTestCount(): Long = successfulTestCount
	override fun getTestCount(): Long = testCount
}

/** A Gradle Logger that captures `lifecycle(...)` calls and answers every other member neutrally. */
private fun capturingLogger(): Pair<Logger, MutableList<String>> {
	val lines = mutableListOf<String>()
	val handler = InvocationHandler { _, method, args ->
		if (method.name == "lifecycle") {
			lines.add(args?.firstOrNull() as? String ?: "")
		}
		when (method.returnType) {
			Void.TYPE -> null
			Boolean::class.javaPrimitiveType -> false
			Int::class.javaPrimitiveType -> 0
			Long::class.javaPrimitiveType -> 0L
			else -> null
		}
	}
	val logger = Proxy.newProxyInstance(
		Logger::class.java.classLoader,
		arrayOf(Logger::class.java),
		handler,
	) as Logger
	return logger to lines
}

/** One listener bound to its temp log file; returns the listener plus the captured console lines. */
private fun newListener(
	logFile: File,
	taskPath: String = ":task:test",
	openLogWriter: (File) -> PrintWriter = { it.printWriter() },
): Pair<TestLogListener, MutableList<String>> {
	val (logger, lines) = capturingLogger()
	return TestLogListener(taskPath, { logFile }, logger, openLogWriter) to lines
}

private fun readLines(logFile: File): List<String> = logFile.readText().trimEnd().lines()

private fun open(listener: TestLogListener): Unit = listener.beforeSuite(rootDesc())

/** Asserts the given block fails with a GradleException whose message names [logFile]: the record of
 *  the failure has to point at the file the operator looks at. */
private fun assertFailsNaming(logFile: File, action: () -> Unit): GradleException {
	val error = assertFailsWith<GradleException> { action() }
	assertTrue(error.message.orEmpty().contains(logFile.path), "the error must name the log file")
	return error
}

/**
 * A PrintWriter whose error flag the test controls, like a disk that stops accepting writes
 * mid-run. `failWrite` simulates a write failure before the run ends; `errorAtClose` simulates
 * one that only surfaces when the file closes. `println`/`flush` keep the write silence of a
 * real disk failure, so only `checkError()` can see the problem.
 */
private class StubPrintWriter : PrintWriter(StringWriter()) {
	var failWrite = false
	var errorAtClose = false
	var flushCount = 0

	override fun println(x: String?) {
		if (failWrite) setError() else super.println(x)
	}

	override fun flush() {
		flushCount++
		if (failWrite) setError() else super.flush()
	}

	override fun close() {
		if (errorAtClose) setError()
		super.close()
	}
}

class TestLogListenerTest {
	// ---------------------------------------------------------------- behavior pins

	@Test
	fun `root suite opens the log file and child suites do not`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-root.log")
		val (listener, _) = newListener(tmp)
		listener.beforeSuite(executorDesc())
		assertFalse(tmp.exists(), "a child suite must not open the log file")
		open(listener)
		assertTrue(tmp.exists(), "the root suite must open (and thus create) the log file")
	}

	@Test
	fun `per test line has result class display name and duration in milliseconds`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-per-test.log")
		val (listener, _) = newListener(tmp)
		open(listener)
		listener.beforeSuite(executorDesc())
		val suite = classDesc("cz.ExampleTest")
		listener.beforeSuite(suite)
		listener.afterTest(testDesc(className = "cz.ExampleTest", parent = suite), FakeTestResult(TestResult.ResultType.SUCCESS))
		assertEquals(
			listOf("START   cz.ExampleTest", "PASSED  cz.ExampleTest > test name (42 ms)"),
			readLines(tmp),
		)
	}

	@Test
	fun `failed and skipped outcomes map to their words with indented stack traces`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-outcomes.log")
		val (listener, _) = newListener(tmp)
		open(listener)
		val trace = RuntimeException("boom")
		listener.afterTest(testDesc(), FakeTestResult(TestResult.ResultType.FAILURE, exceptions = listOf(trace)))
		listener.afterTest(testDesc(), FakeTestResult(TestResult.ResultType.SKIPPED))
		val lines = readLines(tmp)
		val failedIndex = lines.indexOfFirst { it.startsWith("FAILED") }
		assertEquals("FAILED  cz.ExampleTest > test name (42 ms)", lines[failedIndex])
		assertEquals("        java.lang.RuntimeException: boom", lines[failedIndex + 1])
		assertEquals(
			"SKIPPED cz.ExampleTest > test name (42 ms)",
			lines.first { it.startsWith("SKIPPED") },
		)
	}

	@Test
	fun `one START line per class and none for executor or same class nested suites`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-start.log")
		val (listener, _) = newListener(tmp)
		open(listener)
		val executor = executorDesc()
		listener.beforeSuite(executor)
		listener.beforeSuite(classDesc("cz.Foo", parent = executor))
		listener.beforeSuite(classDesc("cz.Foo", parent = classDesc("cz.Foo", parent = executor)))
		listener.beforeSuite(classDesc("cz.Bar", parent = executor))
		assertEquals(listOf("START   cz.Foo", "START   cz.Bar"), readLines(tmp))
	}

	@Test
	fun `totals line lands in the log and on the console exactly once`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-totals.log")
		val (listener, console) = newListener(tmp)
		open(listener)
		listener.afterSuite(
			rootDesc(),
			FakeTestResult(
				TestResult.ResultType.SUCCESS,
				testCount = 3,
				successfulTestCount = 2,
				failedTestCount = 1,
			),
		)
		val totals = ":task:test: 3 tests, 2 passed, 1 failed, 0 skipped"
		assertEquals(listOf(totals), console, "the console carries the totals line exactly once")
		assertEquals(listOf(totals), readLines(tmp), "the log ends with the totals line")
	}

	@Test
	fun `writing after close is a no-op`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-after-close.log")
		val (listener, console) = newListener(tmp)
		open(listener)
		listener.afterSuite(rootDesc(), FakeTestResult(TestResult.ResultType.SUCCESS))
		val before = tmp.readText()
		listener.afterTest(testDesc(), FakeTestResult(TestResult.ResultType.SUCCESS))
		assertEquals(before, tmp.readText(), "late events must not touch the closed log")
		assertEquals(1, console.size, "no second totals line on the console")
	}

	@Test
	fun `two threads writing events lose no lines`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-threads.log")
		val (listener, _) = newListener(tmp)
		open(listener)
		val suite = classDesc("cz.Parallel")
		val perThread = 100
		val threads = (1..2).map { threadId ->
			Thread {
				repeat(perThread) { index ->
					listener.afterTest(
						testDesc(className = "cz.Parallel", parent = suite, displayName = "t${threadId}_$index"),
						FakeTestResult(TestResult.ResultType.SUCCESS),
					)
				}
			}.apply { start() }
		}
		threads.forEach { it.join() }
		listener.afterSuite(rootDesc(), FakeTestResult(TestResult.ResultType.SUCCESS, testCount = (2L * perThread)))
		val passed = readLines(tmp).count { it.startsWith("PASSED") }
		assertEquals(2 * perThread, passed, "no test line may vanish under concurrent writes")
	}

	// ---------------------------------------------------------------- write-failure handling

	@Test
	fun `every written line flushes immediately`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-flush.log")
		val stub = StubPrintWriter()
		val (listener, _) = newListener(tmp, openLogWriter = { stub })
		open(listener)
		val suite = classDesc("cz.Foo")
		listener.beforeSuite(suite)
		listener.afterTest(testDesc(className = "cz.Foo", parent = suite), FakeTestResult(TestResult.ResultType.SUCCESS))
		listener.afterSuite(rootDesc(), FakeTestResult(TestResult.ResultType.SUCCESS, testCount = 1, successfulTestCount = 1))
		// Each line flushes twice by real PrintWriter semantics: once from writeLine and once from
		// checkError(), whose contract flushes the error state out.
		assertEquals(3, stub.flushCount / 2, "each written line flushes right after the write")
		assertEquals(0, stub.flushCount % 2, "the write flush and the checkError flush pair up per line")
	}

	@Test
	fun `a failed write flush throws gradle exception naming the log file`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-fail-write.log")
		val stub = StubPrintWriter().apply { failWrite = true }
		val (listener, _) = newListener(tmp, openLogWriter = { stub })
		open(listener)
		assertFailsNaming(tmp) {
			listener.afterTest(testDesc(), FakeTestResult(TestResult.ResultType.SUCCESS))
		}
	}

	@Test
	fun `a close time write failure prints console totals first then throws`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-fail-close.log")
		val stub = StubPrintWriter().apply { errorAtClose = true }
		val (listener, console) = newListener(tmp, openLogWriter = { stub })
		open(listener)
		assertFailsNaming(tmp) {
			listener.afterSuite(rootDesc(), FakeTestResult(TestResult.ResultType.SUCCESS, testCount = 2, successfulTestCount = 2))
		}
		assertEquals(
			listOf(":task:test: 2 tests, 2 passed, 0 failed, 0 skipped"),
			console,
			"the console carries the totals even when the file write failed",
		)
	}

	@Test
	fun `uncreatable log directory throws a gradle exception naming the path`(@TempDir tmpDir: File) {
		// A regular file as the would-be parent directory of the log: mkdirs() cannot win there.
		val blocker = File(tmpDir, "not-a-directory").apply { createNewFile() }
		val logFile = File(blocker, "sub.log")
		val (listener, _) = newListener(logFile)
		assertFailsNaming(logFile) { open(listener) }
	}

	@Test
	fun `a display name with a line break stays on one log line`(@TempDir tmpDir: File) {
		val tmp = File(tmpDir, "listener-newline.log")
		val (listener, _) = newListener(tmp)
		open(listener)
		listener.beforeSuite(classDesc("cz.Foo\nBar"))
		listener.afterTest(
			testDesc(className = "cz.Foo\nBar", parent = classDesc("cz.Foo\nBar"), displayName = "name one\nname two"),
			FakeTestResult(TestResult.ResultType.SUCCESS),
		)
		assertEquals(
			listOf("START   cz.Foo Bar", "PASSED  cz.Foo Bar > name one name two (42 ms)"),
			readLines(tmp),
		)
	}
}
