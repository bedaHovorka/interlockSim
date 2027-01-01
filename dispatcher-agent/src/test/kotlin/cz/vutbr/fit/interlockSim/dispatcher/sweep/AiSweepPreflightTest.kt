/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.sweep

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.context.watchdog.PREFLIGHT_FAILED_EXIT_CODE
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelAvailability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelShowReply
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * The `aiSweep` side of the LLM run preflight (Issue #1626): the campaign's preflight runs once before the first
 * child and a failure launches nothing; a child's exit 5 is an infrastructure failure with a synthetic abort record.
 * No JVM is forked and no Ollama is contacted.
 */
@DisplayName("aiSweep and the LLM run preflight (Issue #1626)")
class AiSweepPreflightTest {
	@TempDir
	lateinit var outputRoot: Path

	private val mainClass = "cz.vutbr.fit.interlockSim.MainKt"

	private fun grid(example: String = ExampleNames.SHUNTING_LOOP_AI): SweepGrid =
		SweepGrid(endTimeSeconds = 60, repeat = 2, perRunTimeoutSeconds = 30, axes = SweepAxes(example = listOf(example)))

	private val launched = mutableListOf<SweepProcessRequest>()

	private fun runnerExiting(exitCode: Int) =
		SweepProcessRunner { request ->
			launched += request
			SweepProcessResult(exitCode = exitCode, timedOut = false)
		}

	private fun source(
		availability: ModelAvailability,
		reads: AtomicInteger = AtomicInteger()
	) = object : ModelfileHashSource {
		override fun fetch(tag: String) = ModelProfileRecord(tag, null, null)

		override fun show(tag: String): ModelShowReply {
			reads.incrementAndGet()
			return ModelShowReply(fetch(tag), availability)
		}
	}

	@Test
	fun `a failed campaign preflight stops the sweep before run 1`() {
		val checks = AtomicInteger()
		val driver =
			AiSweepDriver(
				store = DefaultRunSnapshotStore(outputRoot),
				processRunner = runnerExiting(0),
				preflight = {
					checks.incrementAndGet()
					"LLM preflight failed: Ollama is not reachable"
				}
			)

		assertFailure { driver.run(grid(), outputRoot, mainClass) }
			.isInstanceOf(SweepPreflightFailedException::class)
			.hasMessage("LLM preflight failed: Ollama is not reachable")
		assertThat(checks.get(), name = "preflight runs").isEqualTo(1)
		assertThat(launched, name = "children launched").isEmpty()
		assertThat(DefaultRunSnapshotStore(outputRoot).readAll(outputRoot), name = "run records").isEmpty()
	}

	@Test
	fun `a resumed sweep with no pending run runs no preflight and renders the report`() {
		AiSweepDriver(DefaultRunSnapshotStore(outputRoot), runnerExiting(0), preflight = { null })
			.run(grid(), outputRoot, mainClass)
		val launchedBefore = launched.size
		Files.deleteIfExists(outputRoot.resolve(REPORT_FILE))

		val summary =
			AiSweepDriver(
				store = DefaultRunSnapshotStore(outputRoot),
				processRunner = runnerExiting(0),
				preflight = { "LLM preflight failed: Ollama is not reachable" }
			).run(grid(), outputRoot, mainClass)

		assertThat(summary.skipped, name = "skipped").isEqualTo(2)
		assertThat(launched.size, name = "children launched on resume").isEqualTo(launchedBefore)
		assertThat(Files.exists(outputRoot.resolve(REPORT_FILE)), name = "report rendered").isTrue()
	}

	@Test
	fun `a mixed grid with only rule-based runs pending runs no preflight`() {
		AiSweepDriver(DefaultRunSnapshotStore(outputRoot), runnerExiting(0), preflight = { null })
			.run(grid(), outputRoot, mainClass)
		val checked = mutableListOf<List<SweepCell>>()
		val mixed =
			grid().copy(axes = SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.SHUNTING_LOOP)))

		val summary =
			AiSweepDriver(
				store = DefaultRunSnapshotStore(outputRoot),
				processRunner = runnerExiting(0),
				preflight = { cells ->
					checked += cells
					"LLM preflight failed: must not be asked"
				}
			).run(mixed, outputRoot, mainClass)

		assertThat(checked, name = "preflight calls").isEmpty()
		assertThat(summary.skipped, name = "skipped LLM runs").isEqualTo(2)
	}

	@Test
	fun `the preflight is given the distinct pending LLM cells only`() {
		val checked = mutableListOf<List<SweepCell>>()
		val mixed =
			grid().copy(axes = SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.SHUNTING_LOOP)))

		AiSweepDriver(
			store = DefaultRunSnapshotStore(outputRoot),
			processRunner = runnerExiting(0),
			preflight = { cells ->
				checked += cells
				null
			}
		).run(mixed, outputRoot, mainClass)

		assertThat(checked.single().map { it.example }).containsExactly(ExampleNames.SHUNTING_LOOP_AI)
	}

	@Test
	fun `an LLM cell whose model has no shipped profile fails the preflight with a message, not an exception`() {
		val reads = AtomicInteger()
		val cells = SweepAxes(example = listOf(ExampleNames.SHUNTING_LOOP_AI), model = listOf(UNSHIPPED)).cells()

		val message = OllamaSweepPreflight(ENDPOINT, source(ModelAvailability.Shown(setOf("tools")), reads)).check(cells)

		assertThat(message).isNotNull().contains("LLM preflight failed")
		assertThat(message).isNotNull().contains(UNSHIPPED)
		assertThat(reads.get(), name = "/api/show reads").isEqualTo(0)
	}

	@Test
	fun `a dry run runs no preflight`() {
		val driver =
			AiSweepDriver(
				store = DefaultRunSnapshotStore(outputRoot),
				processRunner = runnerExiting(0),
				preflight = { error("a dry run must not check Ollama") }
			)

		assertThat(driver.run(grid(), outputRoot, mainClass, dryRun = true).planned).isEqualTo(2)
	}

	@Test
	fun `a child's exit 5 is an infrastructure failure with a synthetic CRASH record`() {
		val summary =
			AiSweepDriver(
				store = DefaultRunSnapshotStore(outputRoot),
				processRunner = runnerExiting(PREFLIGHT_FAILED_EXIT_CODE),
				preflight = { null }
			).run(grid(), outputRoot, mainClass)

		assertThat(summary.aborted, name = "aborted (infrastructure)").isEqualTo(2)
		assertThat(summary.failed, name = "failed (run outcomes)").isEqualTo(0)
		val records = DefaultRunSnapshotStore(outputRoot).readAll(outputRoot)
		assertThat(records.map { it.endCause }).isEqualTo(listOf(RunEndCause.CRASH, RunEndCause.CRASH))
	}

	@Test
	fun `the Ollama preflight reads each LLM model once and passes a tool-capable one`() {
		val reads = AtomicInteger()
		val preflight =
			OllamaSweepPreflight(ENDPOINT, source(ModelAvailability.Shown(setOf("tools", "thinking")), reads))

		assertThat(preflight.check(grid().axes.cells())).isNull()
		assertThat(reads.get(), name = "/api/show reads").isEqualTo(1)
	}

	@Test
	fun `the Ollama preflight names the base URL when Ollama is down`() {
		val message =
			OllamaSweepPreflight(
				ENDPOINT,
				source(ModelAvailability.Unreachable("Connection refused"))
			).check(grid().axes.cells())

		assertThat(message).isNotNull().contains("OLLAMA_BASE_URL")
		assertThat(message).isNotNull().contains(ENDPOINT)
	}

	@Test
	fun `the Ollama preflight does not call a slow Ollama down`() {
		val message =
			OllamaSweepPreflight(
				ENDPOINT,
				source(ModelAvailability.TimedOut("the call did not finish within 5000 ms"))
			).check(grid().axes.cells())

		assertThat(message).isNotNull().contains("did not answer in time")
		assertThat(message).isNotNull().contains(ENDPOINT)
	}

	@Test
	fun `a grid without an LLM cell checks nothing`() {
		val reads = AtomicInteger()
		val preflight = OllamaSweepPreflight(ENDPOINT, source(ModelAvailability.NotPulled, reads))

		assertThat(preflight.check(grid(ExampleNames.SHUNTING_LOOP).axes.cells())).isNull()
		assertThat(reads.get(), name = "/api/show reads").isEqualTo(0)
	}

	@Test
	fun `a model that is not pulled fails with the pull command`() {
		assertFailure {
			val message = OllamaSweepPreflight(ENDPOINT, source(ModelAvailability.NotPulled)).check(grid().axes.cells())
			throw SweepPreflightFailedException(checkNotNull(message))
		}.messageContains("ollama pull")
	}

	private companion object {
		const val ENDPOINT = "http://127.0.0.1:9"
		const val REPORT_FILE = "report.md"
		const val UNSHIPPED = "no-such-model:1b"
	}
}
