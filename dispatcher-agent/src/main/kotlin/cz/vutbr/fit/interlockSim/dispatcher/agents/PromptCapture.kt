/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import cz.vutbr.fit.interlockSim.dispatcher.planner.SilentCycleCause
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The diagnostic capture of what a V2 dispatcher cycle said and heard (Issue #1727), switched on by the system
 * property [PROP_DIR] (`-Dinterlocksim.dispatcher.promptCaptureDir=<dir>`) and **off by default**. The capture sits in
 * the dispatcher itself: nothing stands between it and Ollama, and it changes no run JSON key.
 *
 * A run with the capture on is a **diagnostic run**, not a campaign run: the campaigns run with it off.
 *
 * **One subdirectory per run.** Every run allocates its own directory `run-<UTC start>-p<pid>-<n>` under [dir]
 * ([beginRun]) exclusively (`Files.createDirectory`, so a name another process holds is never reused; the per-JVM
 * counter `n` moves on): the start time and the process id keep two JVMs on one directory apart, and `n` numbers the
 * directories one JVM allocates (an `aiSweep` child is one run per JVM, a GUI session may run several). Nothing is
 * overwritten and every file is attributable to its run. Each run directory holds, with the cycle number `NNNN`
 * counting the cycles that ran an inference, from 1:
 * - `system.txt`: the system prompt, written with the run's first cycle;
 * - `message-NNNN.txt`: the cycle message the model was shown;
 * - `reply-NNNN.json`: a JSON array, one object per `/api/chat` reply of the cycle, with the model's `content`,
 *   `thinking` and `tool_calls` as Ollama returned them;
 * - `tool-results-NNNN.txt`: one line per tool call of the cycle, the call and its result (or its error);
 * - `silent-NNNN.txt`: the silent cause of the cycle ([SilentCycleCause] name), `none` when it was not silent, or
 *   `interrupted` when the run stopped this cycle mid-inference.
 *
 * `system.txt` and `message-*.txt` in one run directory are the input `JsonPlanSeedReproducibilityOllamaTest` reads:
 * its `INTERLOCKSIM_JSONPLAN_MESSAGES` names ONE run directory.
 *
 * A write that fails is logged and never fails the cycle; a run whose directory cannot start is caught at its
 * single calling seam (the plan adapter) and that run goes on uncaptured.
 *
 * @param dir the directory the run directories go to; created on first write
 * @since Issue #1727 (Goal 9B SP11.18)
 */
class PromptCapture(
	private val dir: Path
) {
	companion object {
		private val logger = KotlinLogging.logger {}
		private val json = Json { prettyPrint = true }
		private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
		private val runsInThisJvm = AtomicInteger(0)

		/** The system property that names the capture directory; absent or blank switches the capture off. */
		const val PROP_DIR = "interlocksim.dispatcher.promptCaptureDir"

		/** The file name of the system prompt. */
		const val SYSTEM_FILE = "system.txt"

		/** The capture the process was started with, or `null` when it is off. */
		val active: PromptCapture? by lazy { fromProperties() }

		/** The capture [properties] name, or `null` when [PROP_DIR] is absent, blank or not a usable path. */
		fun fromProperties(properties: (String) -> String? = System::getProperty): PromptCapture? =
			try {
				properties(PROP_DIR)?.takeIf { it.isNotBlank() }?.let { PromptCapture(Path.of(it)) }
			} catch (e: RuntimeException) {
				logger.warn(e) { "PromptCapture: $PROP_DIR is not a usable path; the capture stays off" }
				null
			}

		/** Writes [text] to [file]; a failure is logged and swallowed, as the capture never fails a cycle. */
		internal fun write(
			file: Path,
			text: String
		) {
			try {
				Files.createDirectories(file.parent)
				Files.writeString(file, text)
			} catch (e: Exception) {
				// A diagnostic capture never fails a cycle; a programming error degrades to the warning as well.
				logger.warn(e) { "PromptCapture: could not write $file; the cycle goes on" }
			}
		}
	}

	/** Starts the capture of one run, in its own subdirectory of [dir]; no file is written before its first cycle. */
	fun beginRun(): RunCapture = beginRun(STAMP.format(Instant.now()), ProcessHandle.current().pid())

	/**
	 * [beginRun] with the stamp and the process id named, so a test can pin the no-overwrite guarantee. Two processes
	 * of one container grid can stamp the same second with the same pid and start at the same `n`, so the directory is
	 * allocated exclusively: the first name no other process holds wins, and the next attempt takes the next per-JVM
	 * counter.
	 */
	internal fun beginRun(
		stamp: String,
		pid: Long
	): RunCapture {
		Files.createDirectories(dir)
		// Each attempt takes the next per-JVM counter, so the loop always makes progress; a name another process
		// holds is never reused and the counter is never rewound.
		while (true) {
			val n = runsInThisJvm.incrementAndGet()
			val candidate = dir.resolve("run-$stamp-p$pid-$n")
			try {
				Files.createDirectory(candidate)
				return RunCapture(candidate)
			} catch (e: FileAlreadyExistsException) {
				logger.debug(e) { "PromptCapture: the run directory $candidate exists (another process holds it)" }
			}
		}
	}

	/** The capture of ONE run: its directory, its system prompt (once) and its cycle numbers. */
	class RunCapture internal constructor(
		/** The run's directory. */
		val dir: Path
	) {
		private val systemWritten = AtomicBoolean(false)
		private val cycles = AtomicInteger(0)

		internal fun recordSystem(text: String) {
			if (systemWritten.compareAndSet(false, true)) write(dir.resolve(SYSTEM_FILE), text)
		}

		/** Starts the capture of the run's next cycle; put the result into the coroutine context of its inference. */
		fun beginCycle(): CycleCapture = CycleCapture(this, cycles.incrementAndGet())
	}

	/**
	 * The capture of ONE cycle: a coroutine-context element, as `OllamaCycleReplies` is, so the Ktor plugin and the
	 * tool adapter find it with `currentCoroutineContext()`. Files are written by [finish].
	 */
	class CycleCapture internal constructor(
		private val run: RunCapture,
		private val number: Int
	) : AbstractCoroutineContextElement(Key) {
		/** The context key of [CycleCapture]. */
		companion object Key : CoroutineContext.Key<CycleCapture>

		/** The cycle message the model was shown (a retried cycle shows it again; the last one is kept). */
		@Volatile
		private var message: String? = null
		private val replies = CopyOnWriteArrayList<JsonElement>()
		private val toolResults = CopyOnWriteArrayList<String>()

		/** The system prompt of the run, written to the run's `system.txt` once (the run's first cycle). */
		fun recordSystem(text: String) {
			run.recordSystem(text)
		}

		fun recordMessage(text: String) {
			message = text
		}

		/**
		 * One `/api/chat` reply of the cycle, its `message` element already parsed by the observer's hook: one parse
		 * per reply serves both the capture and the reply stats. An unparseable body is kept as text.
		 */
		fun recordParsedReply(
			message: JsonElement?,
			rawBody: String
		) {
			replies += message ?: JsonPrimitive(rawBody)
		}

		/** One reply of the JSON-plan mode, which reads `content` and `thinking` itself. */
		fun recordReply(
			content: String,
			thinking: String
		) {
			replies += JsonObject(mapOf("content" to JsonPrimitive(content), "thinking" to JsonPrimitive(thinking)))
		}

		/** One tool call of the cycle and what it came to ([ok] false: the tool refused or failed). */
		fun recordToolResult(
			tool: String,
			args: Map<String, Any?>,
			result: String,
			ok: Boolean
		) {
			toolResults += "$tool(${args.entries.joinToString(", ") { "${it.key}=${it.value}" }}) -> " +
				"${if (ok) "ok" else "error"}: ${result.replace('\n', ' ')}"
		}

		/** Writes the cycle's files; [silentCause] is `null` for a cycle that was not silent. */
		fun finish(silentCause: SilentCycleCause?) = writeFiles(silentCause?.name ?: "none")

		/**
		 * Writes the cycle's files when the run stopped this cycle mid-inference: the message and the replies and tool
		 * results already collected are kept, and the silent line reads `interrupted` (a run stopped by its operator
		 * reports no [SilentCycleCause], and the run JSON stays untouched).
		 */
		fun finishInterrupted() = writeFiles("interrupted")

		private fun writeFiles(silentCauseText: String) {
			val dir = run.dir
			val tag = "%04d".format(number)
			message?.let { write(dir.resolve("message-$tag.txt"), it) }
			write(dir.resolve("reply-$tag.json"), json.encodeToString(JsonElement.serializer(), JsonArray(replies.toList())))
			write(
				dir.resolve("tool-results-$tag.txt"),
				// postfix: the file ends with a newline like the other files do; trimStart: a cycle without tool
				// results writes no stray blank line, so every file keeps its documented shape.
				toolResults.joinToString("\n", postfix = "\n").trimStart('\n')
			)
			write(dir.resolve("silent-$tag.txt"), "$silentCauseText\n")
		}
	}
}
