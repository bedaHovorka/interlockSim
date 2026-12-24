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

import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/**
 * The trial sets of the V2 check on the default model (Issue #1630, owner ruling R47; manual, live Ollama, never in
 * CI): 20 trials per V2 tool on the committed corpus ([V2TrialCorpus]), each through the production agent path
 * ([V2TrialRunner.trial]) with a live `qwen2.5:7b-instruct` behind the model server, then its legal calls replayed
 * into the rebuilt state offline ([V2TrialRunner.replay]). It runs only when [ENV_OUT] names an output folder, so an
 * `integrationTest` with Ollama reachable never starts it by accident. The 3 wired `cervenyUjezdAI` runs of the check
 * are `aiSweep` runs (see the PR body).
 *
 * [ENV_TOOL_MODE] picks the tool mode of the trials (Issue #1638: the 20 trials per mode of the interface check);
 * unset, the default profile's inlined transport runs.
 *
 * Writes `trials.tsv` (one line per trial and call), `replies.jsonl` (one line per model call with its reply text,
 * Issue #1804) and `summary.md` (per tool: legal-call rate, target-tool rate
 * and corrected-after-denial rate as k/20, the defects, the reruns, void sets) to that folder.
 *
 * Rerun rule (R50, [OllamaForwarding.rerunReason]): a trial is rerun only for an infrastructure failure before any
 * model output (a transport error, an HTTP failure or a failure of the run), or a rebuilt message that differs from
 * the corpus hash; a model answer, empty or wrong, is never rerun, and a failure after it keeps the trial, noted in
 * `trials.tsv` and `summary.md`. A set that needs more than 2 reruns is void.
 */
@Tag("ollama-test")
@EnabledIfEnvironmentVariable(named = V2TrialLiveCheck.ENV_OUT, matches = ".+")
class V2TrialLiveCheck : DispatcherKoinTestBase() {
	@Test
	fun `run the V2 trial sets on the default model`() {
		val out = File(checkNotNull(System.getenv(ENV_OUT))).apply { mkdirs() }
		val ollama = System.getenv("OLLAMA_BASE_URL")?.takeIf { it.isNotBlank() } ?: DEFAULT_OLLAMA
		val corpusText = checkNotNull(javaClass.getResource(V2TrialCorpus.RESOURCE)).readText()
		val toolMode =
			System.getenv(ENV_TOOL_MODE)?.takeIf { it.isNotBlank() }?.let(ToolMode::valueOf) ?: ToolMode.INLINED_TOOL_CALLS
		val runner =
			V2TrialRunner(
				waitBoundSeconds = V2TrialRun.defaultProfileOnV2().inferenceTimeoutSeconds + LIVE_WAIT_MARGIN_SECONDS,
				toolMode = toolMode
			)
		val sets = V2TrialCorpus.parse(corpusText).groupBy { it.targetTool }
		val results = mutableMapOf<String, SetResult>()
		val trials = StringBuilder(TRIALS_HEADER)
		val replies = StringBuilder()
		val notes = mutableListOf<String>()
		OllamaForwarding.newClient().use { client ->
			for ((tool, entries) in sets) {
				var reruns = 0
				val records = mutableListOf<TrialRecord>()
				for (entry in entries) {
					var record: TrialRecord? = null
					while (record == null && reruns <= MAX_RERUNS) {
						val backend =
							OllamaForwarding(
								ollama,
								V2TrialRun.defaultProfileOnV2().inferenceTimeoutSeconds + LIVE_WAIT_MARGIN_SECONDS,
								client
							)
						val trial = runner.trial(entry, backend)
						val rerun = backend.rerunReason(trial)
						if (rerun != null) {
							reruns++
							println("V2TrialLiveCheck: infrastructure rerun of $entry: $rerun")
						} else {
							// After the model answered, a later failure keeps the trial; it is noted in summary.md.
							backend.failureAfterOutput?.let { notes += "${entry.targetTool} step ${entry.step}: $it" }
							record = runner.replay(trial)
						}
					}
					if (record == null) break
					records += record
					record.calls.ifEmpty { listOf(null) }.forEach { trials.appendLine(trialLine(record, it)) }
					replyLines(record).forEach { replies.appendLine(it) }
				}
				results[tool] = SetResult(records, reruns, void = reruns > MAX_RERUNS)
				out.resolve("trials.tsv").writeText(trials.toString())
				out.resolve("replies.jsonl").writeText(replies.toString())
			}
		}
		out.resolve("summary.md").writeText(summary(V2TrialCorpus.sha256(corpusText), toolMode, results, notes))
		println(out.resolve("summary.md").readText())
	}

	private class SetResult(
		val records: List<TrialRecord>,
		val reruns: Int,
		val void: Boolean
	)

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
			record.defects().joinToString("; "),
			record.runFailure.orEmpty().replace('\n', ' ')
		).joinToString("\t")

	private fun summary(
		corpusSha256: String,
		toolMode: ToolMode,
		results: Map<String, SetResult>,
		notes: List<String>
	): String =
		buildString {
			appendLine("# V2 check trial sets (Issue #1630, R47)")
			appendLine()
			appendLine(
				"Corpus sha256: `$corpusSha256`; model profile `${V2TrialRun.PROFILE_ID}` with prompt variant V2 and " +
					"tool mode `$toolMode`."
			)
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
			appendLine()
			appendLine("## Failures after model output (trial kept, R50)")
			results.values.flatMap { it.records }.filter { it.runFailure != null }.forEach { record ->
				appendLine("- ${record.entry.targetTool} step ${record.entry.step}: run failed: ${record.runFailure}")
			}
			notes.forEach { appendLine("- $it") }
		}

	companion object {
		/**
		 * The `replies.jsonl` lines of [record] (Issue #1804): one per model call of the judged cycle, with the reply's
		 * text and tool calls as Ollama sent them.
		 */
		fun replyLines(record: TrialRecord): List<String> =
			record.exchanges.map { exchange ->
				val message =
					runCatching { Json.parseToJsonElement(exchange.replyBody).jsonObject["message"] as? JsonObject }
						.getOrNull()
				buildJsonObject {
					put("tool", record.entry.targetTool)
					put("step", record.entry.step)
					put("turn", exchange.turn.turnInCycle)
					put("content", message?.get("content") ?: JsonPrimitive(""))
					put("thinking", message?.get("thinking") ?: JsonPrimitive(""))
					put("tool_calls", message?.get("tool_calls") ?: JsonArray(emptyList()))
				}.toString()
			}

		/** Names the output folder; the check runs only when it is set. */
		const val ENV_OUT: String = "INTERLOCKSIM_V2_TRIAL_OUT"

		/** Names the tool mode of the trials (Issue #1638); unset runs the profile's inlined transport. */
		const val ENV_TOOL_MODE: String = "INTERLOCKSIM_V2_TRIAL_TOOL_MODE"

		private const val DEFAULT_OLLAMA = "http://localhost:11434"
		private const val MAX_RERUNS = 2
		private const val LIVE_WAIT_MARGIN_SECONDS = 120L
		private const val TRIALS_HEADER =
			"targetTool\tstep\ttool\targuments\tlegal\tpreCheckCode\tresult\tdefects\trunFailure\n"
	}
}
