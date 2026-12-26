/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.di.coreModule
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.Verbosity
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.util.currentTimeMillisKMP
import cz.vutbr.fit.interlockSim.util.deleteFile
import cz.vutbr.fit.interlockSim.util.readTextFile
import cz.vutbr.fit.interlockSim.util.tempDirectory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.coroutines.delay
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import kotlin.concurrent.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * `fast-sim sim <file> <endTime> --runs-root=<dir>` persists its run like `example` mode (Issue #1485, a review
 * minor of PR #1538): a completed run and a run that a process failure ended are both written, under the run
 * name `sim-<file base name>`. A run the engine-liveness trigger of the run watchdog ended exits 3 and is written
 * with the end cause ENGINE_STALLED; past the grace period the minimal run JSON is written before the exit.
 */
class RunSimPersistsFailedRunTest {
	private companion object {
		const val END_TIME: Long = 120L
		const val FAULT_AT = 20.0
		const val FILE_NAME = "vyhybna.xml"
		const val STEP_NANOS = 10_000_000_000L
		const val NO_GRACE_EXPIRY_SECONDS = 1.0e9
	}

	private var previousLogLevel: Level = KotlinLoggingConfiguration.direct.logLevel
	private val createdPaths = mutableListOf<String>()

	@BeforeTest
	fun setUp() {
		previousLogLevel = KotlinLoggingConfiguration.direct.logLevel
		KotlinLoggingConfiguration.direct.logLevel = Level.WARN
		startKoin { modules(coreModule) }
	}

	@AfterTest
	fun tearDown() {
		stopKoin()
		KotlinLoggingConfiguration.direct.logLevel = previousLogLevel
		createdPaths.reversed().forEach { deleteFile(it) }
		createdPaths.clear()
	}

	private fun newRoot(tag: String): String {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-sim-$tag-${currentTimeMillisKMP()}"
		createdPaths += listOf(root, "$root/rule_based")
		return root
	}

	/** The single run JSON written under [root], recorded for clean-up. */
	private fun writtenFile(root: String): String {
		val path = checkNotNull(listRunFiles("$root/rule_based").singleOrNull()) { "one run JSON under $root" }
		createdPaths += path
		return path
	}

	private fun field(
		path: String,
		key: String
	): String? = Regex("\"$key\": \"([^\"]+)\"").find(readTextFile(path))?.groupValues?.get(1)

	@Test
	fun `the run name of a sim run is sim- and the file base name`() {
		assertThat(simRunName("/some/dir/$FILE_NAME")).isEqualTo("sim-$FILE_NAME")
		assertThat(simRunName(FILE_NAME)).isEqualTo("sim-$FILE_NAME")
	}

	@Test
	fun `a completed sim run is persisted`() {
		val root = newRoot("ok")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit = runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence)

		assertThat(exit, name = "exit code").isEqualTo(0)
		// Issue #1485: only the CLI entry installs a process exit; the default never ends a test process.
		assertThat(ctx.runHarnessSettings.exitAction, name = "exit action").isNull()
		val path = writtenFile(root)
		assertThat(field(path, "example"), name = "example").isEqualTo("sim-$FILE_NAME")
	}

	@Test
	fun `a sim run that a process failure ended is persisted with that cause`() {
		val root = newRoot("failed")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		assertFailsWith<ProcessFailedException> {
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				val wired = checkNotNull(loop.controlStepListener) { "the synchronous dispatcher's step" }
				var activated = false
				loop.controlStepListener =
					ControlStepListener {
						if (!activated) {
							activated = true
							cz.ksimulantenbande.kdisco.Process
								.activate(FaultInjectionProcessFixture(failAt = FAULT_AT))
						}
						wired.onControlStep()
					}
			}
		}

		val path = writtenFile(root)
		assertThat(field(path, "endCause"), name = "end cause").isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
		assertThat(field(path, "example"), name = "example").isEqualTo("sim-$FILE_NAME")
	}

	@Test
	fun `a sim run whose simulated time stops ends by cancellation and exits 3 and is persisted as engine stalled`() {
		val root = newRoot("stalled")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)
		val stuck = FaultInjectionProcessFixture.stuckAt(FAULT_AT)
		val fakeNanos = AtomicLong(0L)
		val exits = mutableListOf<Int>()
		ctx.runHarnessSettings =
			RunHarnessSettings(
				// The grace path is not under test here: a fake clock would race through any short grace period.
				watchdog = WatchdogSettings.DEFAULT.copy(graceSeconds = NO_GRACE_EXPIRY_SECONDS),
				clock = { fakeNanos.value },
				ticker = {
					delay(1L)
					if (stuck.stalled) {
						val _ = fakeNanos.addAndGet(STEP_NANOS)
					}
				}
			)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence, configure = { loop ->
				val wired = checkNotNull(loop.controlStepListener) { "the synchronous dispatcher's step" }
				var activated = false
				loop.controlStepListener =
					ControlStepListener {
						if (!activated) {
							activated = true
							cz.ksimulantenbande.kdisco.Process
								.activate(stuck)
						}
						wired.onControlStep()
					}
			}, exitAction = { exits += it })

		assertThat(exit, name = "exit code").isEqualTo(ENGINE_STALLED_EXIT_CODE)
		assertThat(exits, name = "process exits").isEqualTo(emptyList())
		val path = writtenFile(root)
		assertThat(field(path, "endCause"), name = "end cause").isEqualTo(RunRecordJsonWriter.END_ENGINE_STALLED)
	}

	@Test
	fun `the armed watchdog writes the minimal run JSON at grace expiry and then exits 3`() {
		val root = newRoot("grace")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)
		val exits = mutableListOf<Int>()

		armEngineWatchdog(ctx, persistence) { exits += it }
		ctx.runHarnessSettings.engineStallSink(EngineStallReport(FAULT_AT))
		ctx.runHarnessSettings.exitAction?.invoke(ENGINE_STALLED_EXIT_CODE)

		val path = checkNotNull(listRunFiles("$root/no_dispatcher").singleOrNull()) { "one minimal run JSON" }
		createdPaths += listOf("$root/no_dispatcher", path)
		assertThat(field(path, "endCause"), name = "end cause").isEqualTo(RunRecordJsonWriter.END_ENGINE_STALLED)
		assertThat(field(path, "example"), name = "example").isEqualTo("sim-$FILE_NAME")
		// Issue #1823: a native run has no Java runtime.
		assertThat(readTextFile(path)).contains("\"javaRuntimeVersion\": null")
		assertThat(exits, name = "process exits").isEqualTo(listOf(ENGINE_STALLED_EXIT_CODE))
	}

	@Test
	fun `a run that returns after the watchdog wrote its minimal run JSON writes no second file`() {
		val root = newRoot("race")
		val persistence = RunRecordPersistence(root, ExampleNames.SHUNTING_LOOP, END_TIME)
		// A finite run: the example ends at its end time, so the run record exists.
		NativeExampleRegistry.create(ExampleNames.SHUNTING_LOOP, END_TIME, NativeContextFactory()).use { ctx ->
			ctx.run()

			val stalled = persistence.persistEngineStall(ctx, FAULT_AT)
			val late = persistence.persist(ctx)

			assertThat(stalled, name = "the watchdog's file").isNotNull()
			assertThat(late, name = "the late full record").isEqualTo(PersistOutcome.AlreadyWritten)
		}
		// The example wires the synchronous dispatcher: look under both arm directories.
		val directories = listOf("$root/no_dispatcher", "$root/rule_based")
		val files = directories.flatMap { listRunFiles(it) }
		createdPaths += directories + files
		assertThat(files.size, name = "files in the runs root").isEqualTo(1)
	}
}

/** The `.json` files directly in [directory], by full path; empty when it does not exist. */
@OptIn(ExperimentalForeignApi::class)
private fun listRunFiles(directory: String): List<String> {
	val dir = opendir(directory) ?: return emptyList()
	try {
		val names = mutableListOf<String>()
		while (true) {
			val entry = readdir(dir) ?: break
			val name = entry.pointed.d_name.toKString()
			if (name.endsWith(".json")) names += "$directory/$name"
		}
		return names
	} finally {
		closedir(dir)
	}
}
