/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1577): the Docker image build pins the jar's Build-Commit.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tripwire (Issue #1577): the image build has no `.git`, so the jar's `Build-Commit` manifest attribute (which the
 * replay header pins) comes only from `-PbuildCommit`. The Dockerfile's builder stage takes a `BUILD_COMMIT` build
 * argument and passes it to the `shadowJar` run when it is set; the compose services that build that stage
 * forward it, empty by default (an empty value keeps today's `unknown`). The GitHub token stays a BuildKit secret.
 *
 * It also pins what the `test-runner` stage needs to pass: the `:fast-sim` sources (Issue #1614) and the switch that
 * leaves out the tests with a live Ollama (Issue #1613). The gate builds only `app`, so nothing else would notice.
 *
 * The tripwire runs inside the image test build too, so the two files it reads ride in the build context
 * (`.dockerignore` keeps only deeper `Dockerfile`s out) and are copied beside `ARG BUILD_COMMIT` in the jar
 * layer; the task declares them as inputs, since only their content is checked.
 */
class DockerBuildCommitTripwireTest {
	private val dockerfile = File("../Dockerfile").readText()
	private val compose = File("../docker-compose.yml").readText()
	private val jarBuildScript = File("build.gradle.kts").readText()

	/** The Dockerfile's instructions with their `\` continuation lines joined. */
	private val instructions: List<String> =
		dockerfile
			.replace(Regex("\\\\\\s*\\n"), " ")
			.lines()
			.map { it.trim() }
			.filter { it.isNotEmpty() && !it.startsWith("#") }

	/** The instructions of the `test-runner` stage. */
	private val testStage: List<String> =
		instructions
			.dropWhile { !(it.startsWith("FROM") && it.endsWith("AS test-runner")) }
			.drop(1)
			.takeWhile { !it.startsWith("FROM") }

	@Test
	fun `the builder stage declares BUILD_COMMIT before the shadowJar run`() {
		val builderStart = instructions.indexOfFirst { it.startsWith("FROM") && it.endsWith("AS builder") }
		val argLine = instructions.indexOfFirst { it == "ARG BUILD_COMMIT" || it.startsWith("ARG BUILD_COMMIT=") }
		val shadowJarRun = instructions.indexOfFirst { it.startsWith("RUN") && "shadowJar" in it }

		assertThat(argLine).isGreaterThan(builderStart)
		assertThat(shadowJarRun).isGreaterThan(argLine)
	}

	@Test
	fun `the shadowJar run passes BUILD_COMMIT as -PbuildCommit only when it is set`() {
		val shadowJarRun = instructions.firstOrNull { it.startsWith("RUN") && "shadowJar" in it }

		assertThat(shadowJarRun).isNotNull().contains("\${BUILD_COMMIT:+\"-PbuildCommit=\$BUILD_COMMIT\"}")
	}

	@Test
	fun `the jar build passes the commit only from the buildCommit property`() {
		assertThat(jarBuildScript).contains("findProperty(\"buildCommit\")")
	}

	@Test
	fun `the GitHub token is never a build argument`() {
		assertThat(instructions.filter { it.startsWith("ARG") }.joinToString("\n")).doesNotContain("GITHUB_TOKEN")
	}

	@Test
	fun `the compose services that build the builder stage forward BUILD_COMMIT empty by default`() {
		for (service in listOf("app", "test")) {
			val block = serviceBlock(service)
			assertThat(block, "compose service $service").contains("BUILD_COMMIT: \${BUILD_COMMIT:-}")
		}
	}

	@Test
	fun `the test stage copies the fast-sim sources that the core source scans read - Issue 1614`() {
		assertThat(testStage.filter { it.startsWith("COPY") }.joinToString("\n")).contains("fast-sim/src/")
		assertThat(instructions.filter { it.startsWith("COPY") }.joinToString("\n"))
			.doesNotContain("fast-sim/build.gradle.kts")
	}

	@Test
	fun `only the test stage runs the integration tests without Ollama - Issue 1613`() {
		val testRun = testStage.firstOrNull { it.startsWith("RUN") && "integrationTest" in it }

		assertThat(testRun).isNotNull().contains("-PwithoutOllama=true")
		assertThat((instructions - testStage.toSet()).joinToString("\n")).doesNotContain("withoutOllama")
	}

	/** The text of one top-level compose service, from its `  name:` line to the next service line. */
	private fun serviceBlock(name: String): String {
		val lines = compose.lines()
		val start = lines.indexOfFirst { it == "  $name:" }
		check(start >= 0) { "No compose service $name" }
		val end =
			(start + 1 until lines.size).firstOrNull { Regex("^ {2}[a-z][a-z0-9-]*:$").matches(lines[it]) }
				?: lines.size
		return lines.subList(start, end).joinToString("\n")
	}
}
