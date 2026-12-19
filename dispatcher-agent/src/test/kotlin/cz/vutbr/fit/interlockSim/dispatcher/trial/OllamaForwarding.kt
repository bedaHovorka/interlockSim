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

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The model backend of a live V2 trial (Issue #1630): it forwards every request to the live Ollama at [ollama] and
 * notes each infrastructure failure (a transport error or an HTTP failure) as before or after the model's first
 * output, the target cycle's first answered `/api/chat` turn. Only the first kind reruns a trial (R50, [rerunReason]).
 */
class OllamaForwarding(
	private val ollama: String
) : ModelBackend {
	/** Whether the model has answered a turn of the target cycle. */
	@Volatile
	var answered: Boolean = false
		private set

	/** The first infrastructure failure before the model's first output, or `null`. */
	@Volatile
	var failureBeforeOutput: String? = null
		private set

	/** The first infrastructure failure after the model's first output, or `null`: noted, the trial is kept. */
	@Volatile
	var failureAfterOutput: String? = null
		private set

	private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()

	override fun chat(turn: ChatTurn): String = forward(V2TrialRun.CHAT_PATH, turn.requestBody, chat = true)

	override fun other(
		path: String,
		body: String
	): String = forward(path, body, chat = false)

	/**
	 * Why [trial] is rerun (R50), or `null` when it is kept: a rebuilt message that differs from the corpus hash, an
	 * infrastructure failure before any model output, or the run's own failure before any model output. A failure
	 * after the model answered keeps the trial: a model answer, empty or wrong, is never rerun.
	 */
	fun rerunReason(trial: TrialRecord): String? =
		when {
			!trial.messageMatches -> "message hash"
			failureBeforeOutput != null -> failureBeforeOutput
			trial.runFailure != null && !answered -> "run failure before model output: ${trial.runFailure}"
			else -> null
		}

	private fun note(failure: String) {
		if (answered) {
			if (failureAfterOutput == null) failureAfterOutput = failure
		} else if (failureBeforeOutput == null) {
			failureBeforeOutput = failure
		}
	}

	private fun forward(
		path: String,
		body: String,
		chat: Boolean
	): String =
		try {
			val request =
				HttpRequest
					.newBuilder(URI.create(ollama.trimEnd('/') + path))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(body))
					.build()
			val response = client.send(request, HttpResponse.BodyHandlers.ofString())
			when {
				response.statusCode() != HTTP_OK -> note("HTTP ${response.statusCode()} on $path")
				chat -> answered = true
			}
			response.body()
		} catch (e: IOException) {
			note("transport: $e")
			"{}"
		}

	private companion object {
		const val HTTP_OK = 200
		const val CONNECT_SECONDS = 10L
	}
}
