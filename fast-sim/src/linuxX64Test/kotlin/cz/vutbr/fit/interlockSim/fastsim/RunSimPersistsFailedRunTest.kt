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
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.context.RunHarnessSettings
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.context.watchdog.EngineStallReport
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.di.coreModule
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TextReporter
import cz.vutbr.fit.interlockSim.sim.Verbosity
import cz.vutbr.fit.interlockSim.sim.onRunEnded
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
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * `fast-sim sim <file> <endTime> --runs-root=<dir>` persists its run like `example` mode (Issue #1485, a review
 * minor of PR #1538): a completed run and a run that a process failure ended are both written, under the run
 * name `sim-<file base name>`. A run the engine-liveness trigger of the run watchdog ended exits 3 and is written
 * with the end cause ENGINE_STALLED; past the grace period the minimal run JSON is written before the exit.
 * Issue #1776: a run that returned with a recorded end cause exits 1 with TERMINATED_EARLY, also near the
 * horizon; when such a run also threw, the recorded end decides the exit code, so an engine stall keeps 3.
 * Issue #1968: a returned run short of the horizon with no recorded failure exits 1 and is persisted as
 * TERMINATED_EARLY, also without a runs root; a bare cancellation out of the run without a recorded failure is
 * likewise persisted as TERMINATED_EARLY; a SIGINT before the end keeps 130 and persists nothing.
 */
class RunSimPersistsFailedRunTest {
	private companion object {
		const val END_TIME: Long = 120L
		const val FAULT_AT = 20.0
		const val FILE_NAME = "vyhybna.xml"
		const val RULE_BASED = "rule_based"
		const val NO_DISPATCHER = "no_dispatcher"
		const val STEP_NANOS = 10_000_000_000L
		const val NO_GRACE_EXPIRY_SECONDS = 1.0e9

		/** Inside the horizon tolerance of [END_TIME], so the stop time alone does not make the run an early end. */
		const val STOP_AT = 119.0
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
		SignalState.INTERRUPTED.value = 0
		stopKoin()
		KotlinLoggingConfiguration.direct.logLevel = previousLogLevel
		createdPaths.reversed().forEach { deleteFile(it) }
		createdPaths.clear()
	}

	private fun newRoot(tag: String): String {
		val root = "${tempDirectory().trimEnd('/')}/fast-sim-sim-$tag-${currentTimeMillisKMP()}"
		createdPaths += listOf(root, "$root/$RULE_BASED", "$root/$NO_DISPATCHER")
		return root
	}

	/** The single run JSON written under [root] for the [arm], recorded for clean-up. */
	private fun writtenFile(
		root: String,
		arm: String = RULE_BASED
	): String {
		val path = checkNotNull(listRunFiles("$root/$arm").singleOrNull()) { "one run JSON under $root/$arm" }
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

		var armed: Boolean? = null
		val exit = runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { armed = it.isStallDeferralArmed }

		assertThat(exit, name = "exit code").isEqualTo(0)
		// Issue #1976: a run with a dispatcher does not stop on a normal wait.
		assertThat(armed, name = "stall deferral armed").isEqualTo(true)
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
				activateAtFirstControlStep(loop, FaultInjectionProcessFixture(failAt = FAULT_AT))
			}
		}

		val path = writtenFile(root)
		assertThat(field(path, "endCause"), name = "end cause").isEqualTo(RunRecordJsonWriter.END_PROCESS_FAILED)
		assertThat(field(path, "example"), name = "example").isEqualTo("sim-$FILE_NAME")
	}

	@Test
	fun `an errorStop near the horizon exits 1 and is persisted as terminated early - Issue 1776`() {
		val root = newRoot("error-stop")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess { ctx.errorStop(IllegalStateException("injected")) })
			}

		assertThat(exit, name = "exit code").isEqualTo(1)
		assertThat(ctx.runEnd.value?.failure, name = "recorded end failure").isNotNull()
		assertThat(field(writtenFile(root), "endCause"), name = "end cause")
			.isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
	}

	@Test
	fun `an errorStop exits 1 also without a runs root - Issue 1776`() {
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence = null) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess { ctx.errorStop(IllegalStateException("injected")) })
			}

		assertThat(exit, name = "exit code").isEqualTo(1)
	}

	@Test
	fun `a graceful stop near the horizon still exits 0 and is no early end - Issue 1776`() {
		val root = newRoot("graceful-stop")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess { ctx.stop() })
			}

		assertThat(exit, name = "exit code").isEqualTo(0)
		assertThat(field(writtenFile(root), "endCause"), name = "end cause")
			.isEqualTo(RunRecordJsonWriter.END_NATURAL_COMPLETION)
	}

	@Test
	fun `an errorStop of a run that received SIGINT exits 130 and is not persisted - Issue 1776`() {
		val root = newRoot("error-stop-sigint")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(
					loop,
					StoppingProcess {
						SignalState.INTERRUPTED.value = 1
						ctx.errorStop(IllegalStateException("injected"))
					}
				)
			}

		assertThat(exit, name = "exit code").isEqualTo(SIGINT_EXIT_CODE)
		assertThat(listRunFiles("$root/$RULE_BASED"), name = "written files").isEmpty()
	}

	@Test
	fun `an errorStop whose run JSON cannot be written still exits 1 - Issue 1776`() {
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence("/dev/null/runs", simRunName(FILE_NAME), END_TIME)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess { ctx.errorStop(IllegalStateException("injected")) })
			}

		assertThat(exit, name = "exit code").isEqualTo(1)
	}

	@Test
	fun `a run that throws after an errorStop is persisted with the recorded end - Issue 1776`() {
		val root = newRoot("error-stop-throw")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)
		ctx.onRunEnded { throw CancellationException("injected at the run end") }

		assertFailsWith<CancellationException> {
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess { ctx.errorStop(IllegalStateException("injected")) })
			}
		}

		assertThat(field(writtenFile(root), "endCause"), name = "end cause")
			.isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
	}

	@Test
	fun `a run that throws a bare cancellation while the watchdog recorded the stall exits 3 - Issue 1776`() {
		val root = newRoot("stall-throw")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)
		val stuck = FaultInjectionProcessFixture.stuckAt(FAULT_AT)
		val fakeNanos = AtomicLong(0L)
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
		// The escapee of the run-end delivery carries the run's own failure as suppressed (Issue #1324), so
		// `runFailureOf` finds the stall through the thrown end as well; the pin is that an engine stall
		// survives both routes — the catch consults the recorded one first (Issue #1776, the JVM's
		// `recordedEndOf` before the thrown end).
		ctx.onRunEnded { throw CancellationException("bare injected") }

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence, configure = { loop ->
				activateAtFirstControlStep(loop, stuck)
			})

		assertThat(exit, name = "exit code").isEqualTo(ENGINE_STALLED_EXIT_CODE)
		val path = writtenFile(root)
		assertThat(field(path, "endCause"), name = "end cause").isEqualTo(RunRecordJsonWriter.END_ENGINE_STALLED)
	}

	@Test
	fun `a graceful stop short of the horizon exits 1 and is persisted as terminated early - Issue 1968`() {
		val root = newRoot("short-stop")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess(FAULT_AT) { ctx.stop() })
			}

		assertThat(field(writtenFile(root), "endCause"), name = "end cause")
			.isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
		assertThat(exit, name = "exit code").isEqualTo(1)
	}

	@Test
	fun `a run whose events run out after a silent cancellation exits 1 - Issue 1968`() {
		// The body of the only process is cancelled: kDisco ends it without a failure, and no event is left.
		val root = newRoot("silent-cancellation")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)
		ctx.setMainProcess(CancelledMainProcess())

		val exit =
			try {
				ctx.run()
				finishReturnedRun(
					reporter = TextReporter(Verbosity.QUIET),
					ctx = ctx,
					persistence = persistence,
					endTime = END_TIME
				)
			} finally {
				ctx.close()
			}

		assertThat(ctx.lastRunEndTime, name = "reached time").isEqualTo(FAULT_AT)
		assertThat(ctx.runEnd.value?.failure, name = "recorded end failure").isNull()
		assertThat(field(writtenFile(root, NO_DISPATCHER), "endCause"), name = "end cause")
			.isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
		assertThat(exit, name = "exit code").isEqualTo(1)
	}

	@Test
	fun `a run that stops short exits 1 also without a runs root - Issue 1968`() {
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence = null) { loop ->
				activateAtFirstControlStep(loop, StoppingProcess(FAULT_AT) { ctx.stop() })
			}

		assertThat(exit, name = "exit code").isEqualTo(1)
	}

	@Test
	fun `a run that stops short after SIGINT exits 130 and is not persisted - Issue 1968`() {
		val root = newRoot("short-sigint")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)

		val exit =
			runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) { loop ->
				activateAtFirstControlStep(
					loop,
					StoppingProcess(FAULT_AT) {
						SignalState.INTERRUPTED.value = 1
						ctx.stop()
					}
				)
			}

		assertThat(exit, name = "exit code").isEqualTo(SIGINT_EXIT_CODE)
		assertThat(listRunFiles("$root/$RULE_BASED"), name = "written files").isEmpty()
	}

	@Test
	fun `a bare cancellation out of a run without a failure is persisted as terminated early - Issue 1968`() {
		val root = newRoot("bare-cancellation")
		val ctx = NativeContextFactory().createFromXml(EmbeddedResources.VYHYBNA_XML)
		val persistence = RunRecordPersistence(root, simRunName(FILE_NAME), END_TIME)
		ctx.onRunEnded { throw CancellationException("injected at the run end") }

		assertFailsWith<CancellationException> { runSimContext(ctx, END_TIME, Verbosity.QUIET, persistence) }

		assertThat(field(writtenFile(root), "endCause"), name = "end cause")
			.isEqualTo(RunRecordJsonWriter.END_TERMINATED_EARLY)
	}

	/** A main process whose body is cancelled at [FAULT_AT] simulated seconds. */
	private class CancelledMainProcess : LoopProcess() {
		override suspend fun iteration() {
			hold(FAULT_AT)
			throw CancellationException("injected into a process body")
		}
	}

	/** Runs [stop] at [at] simulated seconds, as an error or a graceful end from inside the run. */
	private class StoppingProcess(
		private val at: Double = STOP_AT,
		private val stop: () -> Unit
	) : Process() {
		override suspend fun actions() {
			hold(at)
			stop()
		}
	}

	private fun activateAtFirstControlStep(
		loop: ShuntingLoop,
		process: Process
	) {
		val wired = checkNotNull(loop.controlStepListener) { "the synchronous dispatcher's step" }
		var activated = false
		loop.controlStepListener =
			ControlStepListener {
				if (!activated) {
					activated = true
					Process.activate(process)
				}
				wired.onControlStep()
			}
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
				activateAtFirstControlStep(loop, stuck)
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

		val path = checkNotNull(listRunFiles("$root/$NO_DISPATCHER").singleOrNull()) { "one minimal run JSON" }
		createdPaths += listOf("$root/$NO_DISPATCHER", path)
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
		val directories = listOf("$root/$NO_DISPATCHER", "$root/$RULE_BASED")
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
