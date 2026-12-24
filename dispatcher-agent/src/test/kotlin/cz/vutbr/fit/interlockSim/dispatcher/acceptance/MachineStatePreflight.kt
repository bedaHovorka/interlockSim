/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.LlmRunPreflight
import cz.vutbr.fit.interlockSim.dispatcher.PreflightVerdict
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Runs one machine-state command and returns its exit code and output; scripted in the CI self-check. */
fun interface CommandRunner {
	fun run(command: List<String>): CommandResult
}

/** What one command gave. */
data class CommandResult(
	val exitCode: Int,
	val output: String
)

/** Runs the command as a process with a bound; a missing binary or a timeout is a failed command. */
object ProcessCommandRunner : CommandRunner {
	private const val TIMEOUT_SECONDS = 60L

	override fun run(command: List<String>): CommandResult =
		try {
			val process = ProcessBuilder(command).redirectErrorStream(true).start()
			val finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
			if (!finished) {
				process.destroyForcibly()
				CommandResult(-1, "timed out after $TIMEOUT_SECONDS s")
			} else {
				CommandResult(process.exitValue(), process.inputStream.bufferedReader().readText())
			}
		} catch (e: IOException) {
			CommandResult(-1, "cannot run: ${e.message}")
		}
}

/** One preflight line of the result file: what was checked, with which command, what it gave, and whether it passed. */
@Serializable
data class PreflightLine(
	val check: String,
	val command: String,
	val output: String,
	val passed: Boolean
)

/** The preflight of one profile (Issue #1631 item 1). */
@Serializable
data class PreflightReport(
	val profile: String,
	val lines: List<PreflightLine>,
	/**
	 * The model load time of the prewarm request, ms: its `load_duration`, or the request's wall time when a load reply
	 * carries none (Issue #1819).
	 */
	val loadMs: Double? = null,
	/** The used and total VRAM after the prewarm, MiB, as `nvidia-smi` reports them. */
	val vram: String? = null,
	/** The measured identity of the model: the Modelfile hash, `num_predict` and digest; `null` where not read. */
	val measured: MeasuredIdentity? = null
) {
	val passed: Boolean get() = lines.all { it.passed }
}

/** The measured identity of a profile's model, pinned at the first preflight (Issue #1631 resume rule). */
@Serializable
data class MeasuredIdentity(
	val modelfileSha256: String?,
	val numPredict: Int?,
	val digest: String?
)

/**
 * The preflight of the acceptance test (Issue #1631 item 1), run once per profile before its first trial. It first
 * takes the verdict of the run-start preflight of #1626 ([LlmRunPreflight.evaluate]) on the one `/api/show` read
 * ([source]: Ollama reachable, the model pulled, `tools`, and `thinking` when the profile sets `think`); it adds no
 * second `/api/show` client, and the Modelfile hash it records comes from the same read. Then it adds only the
 * acceptance lines: a prewarm load (its `load_duration`, or its wall time when a load reply carries none,
 * is the recorded load time), `ollama ps` (100 % GPU, exactly
 * this model loaded), the Ollama version, the model digest, the enforced GPU power limit and the VRAM. A failed line
 * stops the run before the first trial.
 */
class MachineStatePreflight(
	private val endpoint: String,
	private val source: ModelfileHashSource,
	private val commands: CommandRunner = ProcessCommandRunner
) {
	/**
	 * The preflight of [profile]; [runTags] are the derived tags of every profile of the run file, the only models
	 * `ollama ps` may show besides this one (a profile axis loads its derived tags in turn).
	 */
	fun check(
		profile: DispatcherModelProfile,
		runTags: Set<String> = setOf(profile.derivedTag)
	): PreflightReport {
		val tag = profile.derivedTag
		val lines = mutableListOf<PreflightLine>()
		val show = source.show(tag)
		val verdict = LlmRunPreflight.evaluate(show, profile.think, endpoint)
		lines +=
			PreflightLine(
				"run-start preflight (#1626)",
				"POST $endpoint/api/show {\"model\":\"$tag\"}",
				(verdict as? PreflightVerdict.Failed)?.message ?: "passed",
				verdict == PreflightVerdict.Passed
			)
		if (verdict != PreflightVerdict.Passed) return PreflightReport(profile.id, lines)
		val hash = show.profile.modelfileSha256
		val expected = profile.expectedModelfileSha256
		lines +=
			PreflightLine(
				"Modelfile hash and num_predict",
				"the /api/show read above (sha256 of its modelfile, num_predict of its parameters)",
				"$hash, num_predict ${show.profile.numPredict ?: "not set"} (profile expects " +
					"${expected ?: "no pinned hash"}, num_predict ${profile.expectedNumPredict ?: "not set"})",
				hash != null && profile.matches(show.profile) == true
			)
		val body = prewarmBody(tag, profile.numCtx)
		val load = prewarm(body)
		lines += PreflightLine("prewarm load", "POST $endpoint/api/generate $body", load.second, load.first != null)
		lines += psLine(tag, runTags)
		lines += commandLine("Ollama version", listOf("ollama", "--version")) { it.isNotBlank() }
		val (digestLine, digest) = digestLine(tag)
		lines += digestLine
		val (powerLine, vram) = gpuLine()
		lines += powerLine
		return PreflightReport(profile.id, lines, load.first, vram, MeasuredIdentity(hash, show.profile.numPredict, digest))
	}

	private fun commandLine(
		check: String,
		command: List<String>,
		passes: (String) -> Boolean
	): PreflightLine {
		val result = commands.run(command)
		return PreflightLine(
			check,
			command.joinToString(" "),
			result.output.trim(),
			result.exitCode == 0 && passes(result.output)
		)
	}

	/** `ollama ps`: [tag] loaded on 100 % GPU, and no model outside [runTags] loaded. */
	private fun psLine(
		tag: String,
		runTags: Set<String>
	): PreflightLine =
		commandLine("ollama ps: 100% GPU, no other model loaded", listOf("ollama", "ps")) { output ->
			val rows = rowsOf(output)
			val mine = rows.firstOrNull { sameTag(it.first(), tag) }
			mine != null && FULL_GPU in mine.joinToString(" ") && rows.all { row -> runTags.any { sameTag(row.first(), it) } }
		}

	/** `ollama list`: the model's digest (the ID column of its row). */
	private fun digestLine(tag: String): Pair<PreflightLine, String?> {
		val result = commands.run(listOf("ollama", "list"))
		val digest = rowsOf(result.output).firstOrNull { sameTag(it.first(), tag) }?.getOrNull(1)
		return PreflightLine(
			"model digest",
			"ollama list",
			digest ?: result.output.trim(),
			result.exitCode == 0 && digest != null
		) to digest
	}

	/** `nvidia-smi`: the enforced power limit at least [AcceptanceRules.MIN_ENFORCED_POWER_WATTS]; the VRAM in use. */
	private fun gpuLine(): Pair<PreflightLine, String?> {
		val command = listOf("nvidia-smi", "--query-gpu=$GPU_FIELDS", "--format=csv,noheader,nounits")
		val result = commands.run(command)
		val fields =
			result.output
				.lineSequence()
				.firstOrNull { it.isNotBlank() }
				?.split(',')
				?.map { it.trim() }
		val enforced = fields?.getOrNull(1)?.toDoubleOrNull()
		val vram = fields?.takeIf { it.size >= GPU_FIELD_COUNT }?.let { "${it[2]} / ${it[3]} MiB" }
		val passed = result.exitCode == 0 && enforced != null && enforced >= AcceptanceRules.MIN_ENFORCED_POWER_WATTS
		return PreflightLine(
			"enforced GPU power limit >= ${AcceptanceRules.MIN_ENFORCED_POWER_WATTS} W, VRAM",
			command.joinToString(" "),
			result.output.trim(),
			passed
		) to vram
	}

	/**
	 * The prewarm request of [tag]: an empty prompt with the profile's [numCtx], as `OllamaModelPrewarmer` sends it, so
	 * the model is loaded with the cell's context and the first trial does not reload it.
	 */
	private fun prewarmBody(
		tag: String,
		numCtx: Long
	): String = """{"model":"$tag","prompt":"","stream":false,"options":{"num_predict":1,"num_ctx":$numCtx}}"""

	/**
	 * Sends the prewarm [body]; the model load time in ms, or `null` and why not. Ollama 0.40.9 sends no
	 * `load_duration` for a load request, only `done_reason` `load` (Issue #1819): the load time is then the request's
	 * wall time, and the text says so.
	 */
	private fun prewarm(body: String): Pair<Double?, String> =
		try {
			val request =
				HttpRequest
					.newBuilder(URI.create("$endpoint/api/generate"))
					.header("Content-Type", "application/json")
					.timeout(Duration.ofSeconds(PREWARM_TIMEOUT_SECONDS))
					.POST(HttpRequest.BodyPublishers.ofString(body))
					.build()
			val started = System.nanoTime()
			val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
			val wallMs = (System.nanoTime() - started) / NANOS_PER_MILLI
			if (response.statusCode() != HTTP_OK) {
				null to "HTTP ${response.statusCode()}: ${response.body().take(MAX_DETAIL)}"
			} else {
				loadTimeOf(response.body(), wallMs)
			}
		} catch (e: IOException) {
			null to "transport: ${e.message}"
		}

	/** The load time that the prewarm reply [body] gives, as [prewarm] returns it. */
	private fun loadTimeOf(
		body: String,
		wallMs: Double
	): Pair<Double?, String> {
		val reply = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
		val nanos = runCatching { reply?.get("load_duration")?.jsonPrimitive?.doubleOrNull }.getOrNull()
		val reason = runCatching { reply?.get("done_reason")?.jsonPrimitive?.content }.getOrNull()
		return when {
			nanos != null -> (nanos / NANOS_PER_MILLI).let { it to "load_duration %.0f ms".format(it) }
			reason == LOAD_REASON -> wallMs to "load_duration absent; request wall time %.0f ms".format(wallMs)
			else -> null to "load_duration absent"
		}
	}

	private companion object {
		const val LOAD_REASON = "load"
		const val FULL_GPU = "100% GPU"
		const val GPU_FIELDS = "power.limit,enforced.power.limit,memory.used,memory.total"
		const val GPU_FIELD_COUNT = 4
		const val HTTP_OK = 200
		const val MAX_DETAIL = 200
		const val PREWARM_TIMEOUT_SECONDS = 600L
		const val NANOS_PER_MILLI = 1_000_000.0

		/** The table rows of an `ollama ps`/`ollama list` output, split on runs of white space; the header dropped. */
		fun rowsOf(output: String): List<List<String>> =
			output
				.lines()
				.filter { it.isNotBlank() }
				.drop(1)
				.map { it.trim().split(Regex("""\s{2,}|\t""")).filter(String::isNotEmpty) }

		fun sameTag(
			a: String,
			b: String
		): Boolean = a.removeSuffix(":latest") == b.removeSuffix(":latest")
	}
}
