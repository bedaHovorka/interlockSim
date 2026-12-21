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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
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
 * **One subdirectory per run.** Every run takes its own directory `run-<UTC start>-p<pid>-<n>` under [dir]
 * ([beginRun]): the start time and the process id keep two JVMs on one directory apart, `n` counts the runs of one JVM
 * (an `aiSweep` child is one run per JVM, a GUI session may run several). Nothing is overwritten and every file is
 * attributable to its run. Each run directory holds, with the cycle number `NNNN` counting the cycles that ran an
 * inference, from 1:
 * - `system.txt`: the system prompt, written with the run's first cycle;
 * - `message-NNNN.txt`: the cycle message the model was shown;
 * - `reply-NNNN.json`: a JSON array, one object per `/api/chat` reply of the cycle, with the model's `content`,
 *   `thinking` and `tool_calls` as Ollama returned them;
 * - `tool-results-NNNN.txt`: one line per tool call of the cycle, the call and its result (or its error);
 * - `silent-NNNN.txt`: the silent cause of the cycle ([SilentCycleCause] name), or `none` when it was not silent.
 *
 * `system.txt` and `message-*.txt` in one run directory are the input `JsonPlanSeedReproducibilityOllamaTest` reads:
 * its `INTERLOCKSIM_JSONPLAN_MESSAGES` names ONE run directory.
 *
 * A write that fails is logged and never fails the cycle.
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
			} catch (e: IOException) {
				logger.warn(e) { "PromptCapture: could not write $file; the cycle goes on" }
			} catch (e: RuntimeException) {
				logger.warn(e) { "PromptCapture: could not write $file; the cycle goes on" }
			}
		}
	}

	/** Starts the capture of one run, in its own subdirectory of [dir]; no file is written before its first cycle. */
	fun beginRun(): RunCapture {
		val name = "run-${STAMP.format(Instant.now())}-p${ProcessHandle.current().pid()}-${runsInThisJvm.incrementAndGet()}"
		return RunCapture(dir.resolve(name))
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

		private val messages = CopyOnWriteArrayList<String>()
		private val replies = CopyOnWriteArrayList<JsonElement>()
		private val toolResults = CopyOnWriteArrayList<String>()

		/** The system prompt of the run, written to the run's `system.txt` once (the run's first cycle). */
		fun recordSystem(text: String) {
			run.recordSystem(text)
		}

		/** The cycle message the model was shown (a retried cycle shows it again; the last one is kept). */
		fun recordMessage(text: String) {
			messages += text
		}

		/** One `/api/chat` reply, given as its raw body: the `message` object is kept, else the body as text. */
		fun recordReplyBody(body: String) {
			val message =
				try {
					(Json.parseToJsonElement(body) as? JsonObject)?.get("message")
				} catch (e: SerializationException) {
					null
				}
			replies += message ?: JsonPrimitive(body)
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
		fun finish(silentCause: SilentCycleCause?) {
			val dir = run.dir
			val tag = "%04d".format(number)
			messages.lastOrNull()?.let { write(dir.resolve("message-$tag.txt"), it) }
			write(dir.resolve("reply-$tag.json"), json.encodeToString(JsonElement.serializer(), JsonArray(replies.toList())))
			write(dir.resolve("tool-results-$tag.txt"), toolResults.joinToString("\n", postfix = "\n").trimStart('\n'))
			write(dir.resolve("silent-$tag.txt"), (silentCause?.name ?: "none") + "\n")
		}
	}
}
