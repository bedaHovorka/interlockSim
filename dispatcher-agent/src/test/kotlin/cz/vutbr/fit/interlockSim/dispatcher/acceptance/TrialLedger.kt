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

import kotlinx.serialization.json.Json
import java.io.File

/**
 * The resumable ledger of the acceptance test (Issue #1631): one line per finished trial ([TrialOutcome]) in
 * `trials.jsonl` and one per infrastructure failure ([InfraEvent]) in `infra.jsonl`, appended as they happen. A
 * restarted run skips every trial id already finished, as `aiSweep` skips a finished `runId`, and keeps counting the
 * reruns it already spent.
 */
class TrialLedger(
	private val folder: File
) {
	private val trialsFile = folder.resolve(TRIALS)
	private val infraFile = folder.resolve(INFRA)
	private val json = Json { ignoreUnknownKeys = false }

	/** Every finished trial, in order. */
	fun outcomes(): List<TrialOutcome> = lines(trialsFile).map { json.decodeFromString(TrialOutcome.serializer(), it) }

	/** Every infrastructure failure, in order. */
	fun infra(): List<InfraEvent> = lines(infraFile).map { json.decodeFromString(InfraEvent.serializer(), it) }

	/** Whether the trial [id] already finished. */
	fun isDone(id: String): Boolean = outcomes().any { it.id == id }

	fun append(outcome: TrialOutcome) = appendLine(trialsFile, json.encodeToString(TrialOutcome.serializer(), outcome))

	fun append(event: InfraEvent) = appendLine(infraFile, json.encodeToString(InfraEvent.serializer(), event))

	/** The reruns spent on the set whose trial ids start with [setPrefix]. */
	fun reruns(setPrefix: String): Int = infra().count { it.id.startsWith(setPrefix) }

	private fun appendLine(
		file: File,
		line: String
	) {
		folder.mkdirs()
		file.appendText(line + "\n")
	}

	private fun lines(file: File): List<String> =
		if (file.exists()) {
			file.readLines().filter {
				it.isNotBlank()
			}
		} else {
			emptyList()
		}

	companion object {
		const val TRIALS: String = "trials.jsonl"
		const val INFRA: String = "infra.jsonl"
	}
}
