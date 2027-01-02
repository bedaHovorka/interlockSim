/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.isProcessControl
import cz.vutbr.fit.interlockSim.context.watchdog.ENGINE_STALLED_EXIT_CODE
import cz.vutbr.fit.interlockSim.di.coreModule
import cz.vutbr.fit.interlockSim.exceptions.EngineRetryBoundException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailedException
import cz.vutbr.fit.interlockSim.exceptions.ProcessFailure
import cz.vutbr.fit.interlockSim.exceptions.SimulationException
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopException
import cz.vutbr.fit.interlockSim.exceptions.runFailureOf
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.TextReporter
import cz.vutbr.fit.interlockSim.sim.Verbosity
import cz.vutbr.fit.interlockSim.sim.wireSynchronousDispatcher
import io.github.oshai.kotlinlogging.FormattingAppender
import io.github.oshai.kotlinlogging.KLoggingEvent
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.cinterop.staticCFunction
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import platform.posix.SIGINT
import platform.posix.fprintf
import platform.posix.signal
import platform.posix.stderr
import kotlin.concurrent.AtomicInt
import kotlin.system.exitProcess

/** Unix convention exit code for processes terminated by SIGINT (128 + 2). */
internal const val SIGINT_EXIT_CODE = 130

/** Exit code of a run that a failure ended or that stopped short (the JVM's `RunOutcome.TERMINATED_EARLY`). */
private const val FAILED_RUN_EXIT_CODE = 1

/**
 * Holds the atomic SIGINT flag. Encapsulated in an object because the signal handler
 * (a C static function) cannot capture closures — it accesses this singleton directly.
 */
internal object SignalState {
	val INTERRUPTED = AtomicInt(0)
}

/** Returns `true` if a SIGINT signal has been received since program start. */
internal fun isInterrupted(): Boolean = SignalState.INTERRUPTED.value != 0

/**
 * Installs a POSIX signal handler that sets the [SignalState.INTERRUPTED] flag on SIGINT.
 *
 * **Limitation — implicit assumption on ctx.run() behavior:**
 * The handler only sets an atomic flag; it does not forcibly terminate the simulation.
 * Exit code 130 is only reachable if `ctx.run()` throws an exception while the flag is set
 * (e.g., a syscall returns EINTR and kDisco propagates it), or returns with a recorded failure
 * or short of its end time while the flag is set ([finishReturnedRun], Issues #1776, #1968). If the
 * simulation completes normally despite SIGINT (short simulation, or kDisco/libc restarts interrupted syscalls),
 * the process exits 0 with complete results — this is acceptable behavior.
 *
 * True cooperative shutdown (periodic [isInterrupted] checks inside the simulation loop)
 * is future work and would require changes in kDisco or the simulation process itself.
 *
 * **Limitation — signal() vs sigaction() SA_RESTART behavior:**
 * POSIX `signal()` has implementation-defined SA_RESTART semantics. On Linux/glibc,
 * SA_RESTART is set by default, meaning blocking syscalls (read, sleep, etc.) are
 * automatically restarted after the handler returns rather than failing with EINTR.
 * This means `ctx.run()` will likely complete normally after SIGINT — the process then
 * exits 0. Using `sigaction()` with SA_RESTART cleared would give portable control over
 * syscall interruption, but is a non-trivial change deferred to a future iteration.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
private fun installSignalHandler() {
	// See KDoc above for SA_RESTART implications of signal() vs sigaction().
	signal(SIGINT, staticCFunction<Int, Unit> { _ -> SignalState.INTERRUPTED.value = 1 })
}

private const val MIN_ARGS_COUNT = 3
private const val CMD_VERSION = "--version"
private const val CMD_HELP = "--help"
private const val CMD_HELP_SHORT = "-h"
private const val CMD_EXAMPLE = "example"
private const val CMD_SIM = "sim"
private const val CMD_VERBOSE = "--verbose"
private const val CMD_QUIET = "--quiet"
internal const val CMD_DEBUG = "--debug"
private const val VERSION_STRING = "fast-sim 1.0"

/**
 * Custom [FormattingAppender] that writes formatted log messages to stderr.
 * Used when [CMD_DEBUG] is active so that debug output does not pollute
 * the simulation results written to stdout.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal object StderrAppender : FormattingAppender() {
	override fun logFormattedMessage(
		loggingEvent: KLoggingEvent,
		formattedMessage: Any?
	) {
		fprintf(stderr, "%s\n", formattedMessage?.toString() ?: "null")
	}
}

/**
 * The process-wide default appender captured before any call to [configureLogging].
 * Restored when debug mode is disabled so that repeated calls to [configureLogging]
 * do not permanently leak [StderrAppender] into the global configuration.
 */
internal val DEFAULT_APPENDER = KotlinLoggingConfiguration.direct.appender

/**
 * Configures the kotlin-logging global log level.
 *
 * - [debug] = `true`: enables [Level.DEBUG] output routed to stderr via [StderrAppender].
 * - [debug] = `false`: suppresses all log output ([Level.OFF]) and restores the [DEFAULT_APPENDER].
 *
 * It also turns off the line that kotlin-logging 8 prints to stdout when the first logger is created: stdout
 * carries only simulation results. So [main] must call it before it creates any logger.
 */
internal fun configureLogging(debug: Boolean) {
	KotlinLoggingConfiguration.logStartupMessage = false
	if (debug) {
		KotlinLoggingConfiguration.direct.appender = StderrAppender
		KotlinLoggingConfiguration.direct.logLevel = Level.DEBUG
	} else {
		KotlinLoggingConfiguration.direct.appender = DEFAULT_APPENDER
		KotlinLoggingConfiguration.direct.logLevel = Level.OFF
	}
}

/**
 * Filters out all non-positional flag arguments (`--verbose`, `--quiet`, `--debug`,
 * `--runs-root=<dir>`) from [args], returning the remaining positional arguments in order.
 *
 * Extracted as an [internal] function so it can be unit-tested independently of [main].
 */
internal fun filterPositionalArgs(args: Array<String>): Array<String> =
	args
		.filter { it != CMD_VERBOSE && it != CMD_QUIET && it != CMD_DEBUG && !it.startsWith(CMD_RUNS_ROOT_PREFIX) }
		.toTypedArray()

/** Writes [message] followed by a newline to stderr using POSIX [fprintf] (not Kotlin stdlib). */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal fun eprintln(message: String?) {
	fprintf(stderr, "%s\n", message ?: "null")
}

/**
 * Handles `--version`, `--help`, and empty args before Koin is started.
 * For these early-exit arguments, prints the appropriate output and calls [exitProcess].
 * If none of these arguments are present, returns normally and the program continues.
 *
 * Note: `--version` and `--help` are checked position-independently (anywhere in args),
 * so `fast-sim --verbose --help` works correctly. As a side effect, placing them after
 * positional args (e.g. `fast-sim sim file.xml 60 --version`) also triggers early exit —
 * this is intentional: these are meta-flags, not simulation parameters.
 */
private fun handleEarlyExitArgs(args: Array<String>) {
	if (args.isEmpty()) {
		printUsage()
		exitProcess(2)
	}
	if (CMD_VERSION in args) {
		println(VERSION_STRING)
		exitProcess(0)
	}
	if (CMD_HELP in args || CMD_HELP_SHORT in args) {
		printUsage()
		exitProcess(0)
	}
}

private fun parseVerbosity(args: Array<String>): Verbosity =
	when {
		CMD_QUIET in args && CMD_VERBOSE in args -> {
			eprintln("Warning: both --quiet and --verbose specified; --quiet takes precedence")
			Verbosity.QUIET
		}

		CMD_QUIET in args -> {
			Verbosity.QUIET
		}

		CMD_VERBOSE in args -> {
			Verbosity.VERBOSE
		}

		else -> {
			Verbosity.DEFAULT
		}
	}

/**
 * Entry point for the :fast-sim native CLI binary.
 *
 * Supported modes:
 * - `fast-sim example <name> <endTime>` — run a built-in example
 * - `fast-sim sim <path> <endTime>` — run simulation from XML file
 * - `fast-sim --version` — print version and exit (no Koin started)
 * - `fast-sim --help` / `fast-sim -h` — print usage and exit 0 (no Koin started)
 * - `fast-sim --debug ...` — enable DEBUG logging to stderr
 * - `fast-sim example <name> <endTime> --runs-root=<dir>` — also write the run JSON under `<dir>`
 *   (Issue #1327) and print its path to stderr; `sim` mode accepts the flag too (Issue #1485) and files its run
 *   under `sim-<file base name>`
 * - No args or unknown command → print usage to stderr, exit 2
 *
 * Exit codes: 0 = success, 1 = simulation/runtime error, also a run that returned with a recorded failure
 * (Issue #1776) or stopped short of its end time (Issue #1968), 2 = invalid arguments, 3 = the run watchdog
 * found simulated time stopped (Issue #1485), 130 = a SIGINT while the run ended failed or short of its end time
 *
 * @since Issue #415 (fast-sim native CLI)
 */
@Suppress("TooGenericExceptionCaught")
fun main(args: Array<String>) {
	handleEarlyExitArgs(args)

	installSignalHandler()
	val isDebug = CMD_DEBUG in args
	configureLogging(isDebug)
	startKoin { modules(coreModule) }

	val verbosity = parseVerbosity(args)
	val positionalArgs = filterPositionalArgs(args)

	val factory = NativeContextFactory()
	val exitCode =
		try {
			val runsRoot = parseRunsRoot(args)
			if (positionalArgs.isEmpty()) {
				printUsage()
				2
			} else {
				when (positionalArgs[0]) {
					CMD_EXAMPLE -> {
						runExample(args = positionalArgs, factory = factory, verbosity = verbosity, runsRoot = runsRoot)
					}

					CMD_SIM -> {
						runSim(args = positionalArgs, factory = factory, verbosity = verbosity, runsRoot = runsRoot)
					}

					else -> {
						printUsage()
						2
					}
				}
			}
		} catch (e: IllegalArgumentException) {
			eprintln("Error: ${e.message ?: e::class.simpleName}")
			2
		} catch (e: Exception) {
			eprintln("Error: ${e.message ?: e::class.simpleName}")
			FAILED_RUN_EXIT_CODE
		} finally {
			stopKoin()
		}

	exitProcess(exitCode)
}

@Suppress("ReturnCount")
private fun runExample(
	args: Array<String>,
	factory: NativeContextFactory,
	verbosity: Verbosity,
	runsRoot: String?
): Int {
	if (args.size < MIN_ARGS_COUNT) {
		printUsage()
		return 2
	}
	val name = args[1]
	val endTime =
		args[2].toLongOrNull() ?: run {
			eprintln("Error: endTime must be a number, got '${args[2]}'")
			return 2
		}
	val ctx = NativeExampleRegistry.create(name, endTime, factory)
	val reporter = TextReporter(verbosity)
	ctx.addPropertyChangeListener(reporter)
	val persistence = runsRoot?.let { RunRecordPersistence(it, name, endTime) }
	armEngineWatchdog(ctx, persistence, NATIVE_PROCESS_EXIT)
	try {
		ctx.run()
		return finishReturnedRun(reporter = reporter, ctx = ctx, persistence = persistence, endTime = endTime)
	} catch (
		@Suppress("TooGenericExceptionCaught") e: Exception
	) {
		persistence?.let { persistThrownRun(it, ctx, e) }
		return engineStalledExitCode(ctx.runEnd.value?.failure ?: e) ?: handleInterruptedRun(reporter, ctx, e)
	} finally {
		ctx.close()
	}
}

@Suppress("ReturnCount")
private fun runSim(
	args: Array<String>,
	factory: NativeContextFactory,
	verbosity: Verbosity,
	runsRoot: String?
): Int {
	if (args.size < MIN_ARGS_COUNT) {
		printUsage()
		return 2
	}
	val path = args[1]
	val endTime =
		args[2].toLongOrNull() ?: run {
			eprintln("Error: endTime must be a number, got '${args[2]}'")
			return 2
		}
	val ctx = factory.createFromFile(path)
	val issues = ShuntingLoopNetworkValidator.validateShuntingLoopCompatible(ctx)
	if (issues.isNotEmpty()) {
		ctx.close()
		eprintln("Error: network is not ShuntingLoop-compatible (required by ShuntingLoop process)")
		eprintln("  Issues:")
		for (issue in issues) {
			eprintln("    - $issue")
		}
		eprintln("  Canonical example: core/src/commonMain/resources/cz/vutbr/fit/interlockSim/resource/vyhybna.xml")
		return 2
	}
	val persistence = runsRoot?.let { RunRecordPersistence(it, simRunName(path), endTime) }
	return runSimContext(
		ctx = ctx,
		endTime = endTime,
		verbosity = verbosity,
		persistence = persistence,
		exitAction = NATIVE_PROCESS_EXIT
	)
}

/**
 * The run name a `sim` run's JSON is filed under (Issue #1485): `sim-` and the file's base name with its
 * extension, never a path.
 */
internal fun simRunName(path: String): String = "sim-${path.substringAfterLast('/')}"

/**
 * Runs [ctx] as `sim` mode does: a [ShuntingLoop] to [endTime] with the synchronous rule-based dispatcher.
 * With [persistence] the run is persisted as `example` mode persists it (Issue #1485, a review minor of
 * PR #1538): a run that returned through [finishReturnedRun], a run that threw (a process failure, the
 * kernel's retry bound, the run watchdog) through [persistThrownRun]. [configure] sees the wired loop before the run
 * (a test seam). The run watchdog's engine-liveness trigger is armed ([armEngineWatchdog]) with [exitAction]
 * (Issue #1485): `null` by default, so a test never ends its process; `runSim` passes [NATIVE_PROCESS_EXIT].
 * Closes [ctx].
 *
 * @return the exit code. A run that returned: [finishReturnedRun] decides it — 0, else [SIGINT_EXIT_CODE],
 *   [ENGINE_STALLED_EXIT_CODE] or 1, the recorded end deciding first (Issue #1776), then the reached time (Issue
 *   #1968). A run that threw:
 *   [ENGINE_STALLED_EXIT_CODE] when the recorded or the thrown failure is an engine stall (the recorded end
 *   deciding, Issue #1776), [SIGINT_EXIT_CODE] when only SIGINT reached the run, else the failure propagates.
 */
internal fun runSimContext(
	ctx: DefaultSimulationContext,
	endTime: Long,
	verbosity: Verbosity,
	persistence: RunRecordPersistence?,
	exitAction: ((Int) -> Unit)? = null,
	configure: (ShuntingLoop) -> Unit = {}
): Int {
	val reporter = TextReporter(verbosity)
	ctx.addPropertyChangeListener(reporter)
	try {
		val loop = ShuntingLoop(ctx, endTime)
		loop.installStallDeferral()
		wireSynchronousDispatcher(ctx, loop)
		configure(loop)
		ctx.setMainProcess(loop)
		armEngineWatchdog(ctx, persistence, exitAction)
		ctx.run()
		return finishReturnedRun(reporter = reporter, ctx = ctx, persistence = persistence, endTime = endTime)
	} catch (
		@Suppress("TooGenericExceptionCaught") e: Exception
	) {
		persistence?.let { persistThrownRun(it, ctx, e) }
		return engineStalledExitCode(ctx.runEnd.value?.failure ?: e) ?: handleInterruptedRun(reporter, ctx, e)
	} finally {
		ctx.close()
	}
}

/**
 * Ends a run that threw nothing: prints its summary, persists it through [persistence] and returns the exit code. The
 * run can still have recorded a failure (an `errorStop` ends the run by a graceful stop), also near the horizon; the
 * recorded end then decides, as in the JVM's `Main.runAndReport` (Issues #1724, #1776).
 *
 * @return [exitCodeWithoutFailure] for a run without a recorded failure; else [SIGINT_EXIT_CODE] when SIGINT was
 *   received, [ENGINE_STALLED_EXIT_CODE] for an engine stall, and [FAILED_RUN_EXIT_CODE] for any other failure.
 */
internal fun finishReturnedRun(
	reporter: TextReporter,
	ctx: DefaultSimulationContext,
	persistence: RunRecordPersistence?,
	endTime: Long
): Int {
	printRunSummary(reporter, ctx)
	val failure = ctx.runEnd.value?.failure
	if (failure == null) {
		persistence?.let { persistAndReport(it, ctx) }
		return exitCodeWithoutFailure(ctx.lastRunEndTime, endTime)
	}
	// What the run recorded through errorStopFailure (Issue #1988): the run failure itself when the error is one,
	// else a wrapper SimulationException around the error.
	val reason =
		failure.message?.ifEmpty { null } ?: (failure.cause ?: failure)::class.simpleName.orEmpty().ifEmpty { "unknown" }
	eprintln("Error: the run ended early: $reason")
	persistence?.let { persistRecordedFailure(it, ctx, failure) }
	return if (isInterrupted()) SIGINT_EXIT_CODE else engineStalledExitCode(failure) ?: FAILED_RUN_EXIT_CODE
}

/**
 * The exit code of a run without a recorded failure that [reached] this simulated time (Issue #1968), as the JVM's
 * `Main.classifyRun` decides it: 0 near [endTime], else [FAILED_RUN_EXIT_CODE], or [SIGINT_EXIT_CODE] after a SIGINT.
 */
private fun exitCodeWithoutFailure(
	reached: Double?,
	endTime: Long
): Int {
	// A run that returned always carries the reached time (run()'s finally sets it), so reached == null is defensive
	// and unreachable; changing it in either direction needs the traffic-simulation-expert (Issue #1968 review).
	if (reached == null || RunRecordJsonWriter.reachedHorizon(reached, endTime.toDouble())) return 0
	eprintln(
		"Error: the run ended early: it reached $reached s of $endTime s. It was stopped, or no event was left, " +
			"which normally means a deadlock in the network."
	)
	return if (isInterrupted()) SIGINT_EXIT_CODE else FAILED_RUN_EXIT_CODE
}

/**
 * Handles exceptions thrown during simulation execution.
 * If SIGINT was received (mid-run interruption), prints partial summary and returns 130.
 * Otherwise, re-throws the original exception.
 */
private fun handleInterruptedRun(
	reporter: TextReporter,
	env: SimulationEnvironment,
	e: Exception
): Int {
	if (isInterrupted()) {
		// Safe: TextReporter captures data at PropertyChangeEvent time, not at print time,
		// so printSummary() does not depend on live context state. The run record is filled in
		// run()'s own cleanup, so it is there unless the run never started (Issue #676).
		printRunSummary(reporter, env)
		return SIGINT_EXIT_CODE
	}
	throw e
}

/**
 * Persists the run of [env] that ended with [failure], when the run itself produced its record (Issue #1327,
 * #1112): a run that a process failure, the kernel's retry bound or the run watchdog (Issue #1485) ended is
 * persisted with that cause, as on the JVM (`Main.runAndReport`); the run end was delivered, so its record
 * exists. Any other failure writes nothing.
 *
 * @return what [persistAndReport] did; `null` for any other failure or when the file could not be written.
 */
internal fun persistFailedRun(
	persistence: RunRecordPersistence,
	env: SimulationEnvironment,
	failure: Exception
): PersistOutcome? =
	// Also a failure a run-end cancellation carries as suppressed (Issue #1324), as on the JVM.
	when (val runFailure = runFailureOf(failure)) {
		is ProcessFailedException -> persistAndReport(persistence, env, processFailure = runFailure.processFailure)
		is EngineRetryBoundException -> persistAndReport(persistence, env, engineRetryBound = true)
		is WatchdogStopException -> persistAndReport(persistence, env, watchdogStop = runFailure.stopCause)
		else -> null
	}

/**
 * Persists the run of [ctx] that threw [thrown]: with the failure the context recorded as the run's one end cause when
 * there is one, else with [thrown] itself (Issue #1776; the order of the JVM's `Main.runAndReport`). A bare
 * cancellation, which holds no failure, is persisted as an early end (Issue #1968).
 *
 * @return what [persistRecordedFailure] (the recorded end), [persistFailedRun] ([thrown]) or [persistAndReport]
 *   (`endedEarly`) did; `null` for any other failure in [thrown] or when the file could not be written.
 */
private fun persistThrownRun(
	persistence: RunRecordPersistence,
	ctx: DefaultSimulationContext,
	thrown: Exception
): PersistOutcome? {
	// The recorded end decides which failure the JSON holds; the persist outcome itself (AlreadyWritten, an
	// interrupt, a write failure) is only reported on stderr and writes nothing again.
	val recorded = ctx.runEnd.value?.failure
	return when {
		recorded != null -> persistRecordedFailure(persistence, ctx, recorded)
		runFailureOf(thrown) == null && isProcessControl(thrown) -> persistAndReport(persistence, ctx, endedEarly = true)
		else -> persistFailedRun(persistence, ctx, thrown)
	}
}

/**
 * Persists the run of [env] with its recorded [failure]: with its own end cause when it has one ([persistFailedRun]),
 * else as a run that ended early (the recorded failure is a plain [SimulationException] only when the `errorStop`
 * error is no run failure; Issues #1776, #1988).
 *
 * @return what [persistFailedRun] or [persistAndReport] (`endedEarly`) did; `null` when the file could not be
 *   written.
 */
private fun persistRecordedFailure(
	persistence: RunRecordPersistence,
	env: SimulationEnvironment,
	failure: SimulationException
): PersistOutcome? =
	if (runFailureOf(failure) != null) {
		persistFailedRun(persistence, env, failure)
	} else {
		persistAndReport(persistence, env, endedEarly = true)
	}

/**
 * Writes the run JSON of [env] through [persistence] and reports the outcome on stderr, never on stdout
 * (Issue #1327). A file that cannot be written is a lost data point, not a failed run, so the exit code
 * stays as it is -- the JVM's `finishAndPersist` treats a write failure the same way.
 *
 * @return what [RunRecordPersistence.persist] did; `null` when the file could not be written.
 */
private fun persistAndReport(
	persistence: RunRecordPersistence,
	env: SimulationEnvironment,
	processFailure: ProcessFailure? = null,
	engineRetryBound: Boolean = false,
	watchdogStop: WatchdogStopCause? = null,
	endedEarly: Boolean = false
): PersistOutcome? {
	val outcome =
		try {
			persistence.persist(
				env = env,
				processFailure = processFailure,
				engineRetryBound = engineRetryBound,
				watchdogStop = watchdogStop,
				endedEarly = endedEarly
			)
		} catch (e: IllegalStateException) {
			eprintln("Error: run record not written: ${e.message ?: e::class.simpleName}")
			return null
		}
	eprintln(
		when (outcome) {
			is PersistOutcome.Written -> "Run record written: ${outcome.path}"
			PersistOutcome.NoRecord -> "Run record not written: the run has not ended"
			PersistOutcome.AlreadyWritten -> "Run record not written: the watchdog's minimal record came first"
			PersistOutcome.Interrupted -> "Run record not written: the run was interrupted"
		}
	)
	return outcome
}

/** Prints the reporter's summary line, the run record line (Issue #676) and its performance row (Issue #1306). */
private fun printRunSummary(
	reporter: TextReporter,
	env: SimulationEnvironment
) {
	reporter.printSummary()
	println(runRecordLine(env))
	println(runPerformanceLine(env))
}

private fun printUsage() {
	eprintln(
		"""
		Usage:
		  fast-sim [$CMD_VERBOSE|$CMD_QUIET] $CMD_EXAMPLE <name> <endTime>   Run a built-in example (available: ${NativeExampleRegistry.AVAILABLE})
		  fast-sim [$CMD_VERBOSE|$CMD_QUIET] $CMD_SIM <path> <endTime>       Run simulation from XML file (ShuntingLoop process; vyhybna.xml-like station required)
		  fast-sim $CMD_VERSION                                Print version
		  fast-sim $CMD_HELP / $CMD_HELP_SHORT                          Print this help

		Flags (combinable with any mode):
		  $CMD_DEBUG                                          Enable DEBUG-level logging output to stderr
		  ${CMD_RUNS_ROOT_PREFIX}<dir>                               $CMD_EXAMPLE and $CMD_SIM modes: also write the run JSON under <dir>/<arm>/ (path on stderr)
		""".trimIndent()
	)
}
