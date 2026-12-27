/*
 * interlocksim.test-output — what every test task prints and logs (Issue #1823).
 *
 * Console: the standard Gradle output (progress bars with test counts in a terminal), every failed test with
 * its full stack trace, and one total line per task. Do not add "passed" or "skipped" events: the single test
 * methods are in build/test-logs/<task>.log of the module.
 *
 * AbstractTestTask covers the JVM Test tasks and the Kotlin/Native ones.
 */

import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

tasks.withType<AbstractTestTask>().configureEach {
	testLogging {
		events(TestLogEvent.FAILED)
		exceptionFormat = TestExceptionFormat.FULL
		showExceptions = true
		showCauses = true
		showStackTraces = true
	}

	val testLog = layout.buildDirectory.file("test-logs/$name.log")
	// A declared output, so a JVM test task that comes from the build cache brings its log back. The
	// native test tasks carry no @CacheableTask, so their log is always freshly written (Issue #1823).
	outputs.file(testLog).withPropertyName("testLog")
	addTestListener(TestLogListener(path, { testLog.get().asFile }, logger))
}
