/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The trial sets of the V2 check on the default model (Issue #1630, owner ruling R47; manual, live Ollama, never in
 * CI): 20 trials per V2 tool on the committed corpus ([V2TrialCorpus]), each through the production agent path
 * ([V2TrialRunner.trial]) with a live `qwen2.5:7b-instruct` behind the model server, then its legal calls replayed
 * into the rebuilt state offline ([V2TrialRunner.replay]). It runs only when [ENV_OUT] names an output folder, so an
 * `integrationTest` with Ollama reachable never starts it by accident. The 3 wired `cervenyUjezdAI` runs of the check
 * are `aiSweep` runs (see the PR body).
 *
 * Writes `trials.tsv` (one line per trial and call) and `summary.md` (per tool: legal-call rate, target-tool rate
 * and corrected-after-denial rate as k/20, the defects, the reruns, void sets) to that folder.
 *
 * Rerun rule (R50): a trial is rerun only for an infrastructure failure (a transport error or an HTTP failure before
 * any model output, or a rebuilt message that differs from the corpus hash); a model answer, empty or wrong, is never
 * rerun. A set that needs more than 2 reruns is void.
 */
@Tag("ollama-test")
@EnabledIfEnvironmentVariable(named = V2TrialLiveCheck.ENV_OUT, matches = ".+")
class V2TrialLiveCheck : DispatcherKoinTestBase() {
	@Test
	fun `run the V2 trial sets on the default model`() {
		val out = File(checkNotNull(System.getenv(ENV_OUT))).apply { mkdirs() }
		val ollama = System.getenv("OLLAMA_BASE_URL")?.takeIf { it.isNotBlank() } ?: DEFAULT_OLLAMA
		val corpusText = checkNotNull(javaClass.getResource(V2TrialCorpus.RESOURCE)).readText()
		val runner =
			V2TrialRunner(
				waitBoundSeconds = V2TrialRun.defaultProfileOnV2().inferenceTimeoutSeconds + LIVE_WAIT_MARGIN_SECONDS,
				track = { it.tracked() }
			)
		val sets = V2TrialCorpus.parse(corpusText).groupBy { it.targetTool }
		val results = mutableMapOf<String, SetResult>()
		val trials = StringBuilder(TRIALS_HEADER)
		for ((tool, entries) in sets) {
			var reruns = 0
			val records = mutableListOf<TrialRecord>()
			for (entry in entries) {
				var record: TrialRecord? = null
				while (record == null && reruns <= MAX_RERUNS) {
					val backend = Forwarding(ollama)
					val trial = runner.trial(entry, backend)
					if (backend.infraFailure != null || !trial.messageMatches) {
						reruns++
						println("V2TrialLiveCheck: infrastructure rerun of $entry: ${backend.infraFailure ?: "message hash"}")
					} else {
						record = runner.replay(trial)
					}
				}
				if (record == null) break
				records += record
				record.calls.ifEmpty { listOf(null) }.forEach { trials.appendLine(trialLine(record, it)) }
			}
			results[tool] = SetResult(records, reruns, void = reruns > MAX_RERUNS)
			out.resolve("trials.tsv").writeText(trials.toString())
		}
		out.resolve("summary.md").writeText(summary(V2TrialCorpus.sha256(corpusText), results))
		println(out.resolve("summary.md").readText())
	}

	private class SetResult(
		val records: List<TrialRecord>,
		val reruns: Int,
		val void: Boolean
	)

	/** A model backend that forwards every request to the live Ollama and notes an infrastructure failure. */
	private class Forwarding(
		private val ollama: String
	) : ModelBackend {
		@Volatile
		var infraFailure: String? = null

		private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()

		override fun chat(turn: ChatTurn): String = forward(V2TrialRun.CHAT_PATH, turn.requestBody)

		override fun other(
			path: String,
			body: String
		): String = forward(path, body)

		private fun forward(
			path: String,
			body: String
		): String =
			try {
				val request =
					HttpRequest
						.newBuilder(URI.create(ollama.trimEnd('/') + path))
						.header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString(body))
						.build()
				val response = client.send(request, HttpResponse.BodyHandlers.ofString())
				if (response.statusCode() != HTTP_OK) infraFailure = "HTTP ${response.statusCode()} on $path"
				response.body()
			} catch (e: IOException) {
				infraFailure = "transport: $e"
				"{}"
			}
	}

	private fun trialLine(
		record: TrialRecord,
		call: TrialJudge.Judged?
	): String =
		listOf(
			record.entry.targetTool,
			record.entry.step,
			call?.tool ?: "(no call)",
			call?.arguments?.toString().orEmpty(),
			call?.legal ?: "",
			call?.preCheckCode.orEmpty(),
			call?.result.orEmpty().replace('\n', ' '),
			record.defects().joinToString("; ")
		).joinToString("\t")

	private fun summary(
		corpusSha256: String,
		results: Map<String, SetResult>
	): String =
		buildString {
			appendLine("# V2 check trial sets (Issue #1630, R47)")
			appendLine()
			appendLine("Corpus sha256: `$corpusSha256`; model profile `${V2TrialRun.PROFILE_ID}` with prompt variant V2.")
			appendLine()
			appendLine(
				"| Tool | Trials | Legal-call rate | Target-tool rate | Corrected after denial | Defects | Reruns | Void |"
			)
			appendLine("|---|---|---|---|---|---|---|---|")
			for ((tool, set) in results) {
				val n = set.records.size
				val denied = set.records.mapNotNull { it.correctedAfterDenial }
				appendLine(
					"| `$tool` | $n | ${set.records.count { it.anyLegal }}/$n | ${set.records.count { it.targetCalled }}/$n | " +
						"${denied.count { it }}/${denied.size} | ${set.records.sumOf { it.defects().size }} | ${set.reruns} | " +
						"${if (set.void) "void" else "no"} |"
				)
			}
			appendLine()
			appendLine("## Defects")
			results.values.flatMap { it.records }.forEach { record ->
				record.defects().forEach { appendLine("- ${record.entry.targetTool} step ${record.entry.step}: $it") }
			}
		}

	companion object {
		/** Names the output folder; the check runs only when it is set. */
		const val ENV_OUT: String = "INTERLOCKSIM_V2_TRIAL_OUT"

		private const val DEFAULT_OLLAMA = "http://localhost:11434"
		private const val MAX_RERUNS = 2
		private const val HTTP_OK = 200
		private const val CONNECT_SECONDS = 10L
		private const val LIVE_WAIT_MARGIN_SECONDS = 120L
		private const val TRIALS_HEADER =
			"targetTool\tstep\ttool\targuments\tlegal\tpreCheckCode\tresult\tdefects\n"
	}
}
