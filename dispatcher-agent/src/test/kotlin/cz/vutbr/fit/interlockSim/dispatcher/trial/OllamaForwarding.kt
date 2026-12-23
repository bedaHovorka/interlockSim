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
 * The model backend of a live V2 trial (Issues #1630, #1631): it forwards every request to the live Ollama at [ollama]
 * unchanged, returns Ollama's own reply body, and notes each infrastructure failure (a transport error, an HTTP
 * failure, or no response within [responseTimeoutSeconds]) as before or after the model's first output, the target
 * cycle's first answered `/api/chat` turn. Only the first kind reruns a trial (R50, [rerunReason]).
 *
 * @param responseTimeoutSeconds the response deadline of each forwarded request: the profile's inference timeout plus
 *   the lock-step margin, so a stalled Ollama reply cannot outlive the trial that asked for it (it runs on the trial
 *   server's worker, which a timed-out agent request does not cancel); a deadline passed is a transport failure
 * @param client the HTTP client, shared by all attempts of a live check or a harness and closed by its creator
 *   (Issue #1807: a client per attempt is never closed and fills the heap); [newClient] makes one
 */
class OllamaForwarding(
	private val ollama: String,
	private val responseTimeoutSeconds: Long,
	private val client: HttpClient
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
	fun rerunReason(trial: TrialRecord): String? = rerunReasonOf(trial, failureBeforeOutput, answered)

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
					.timeout(Duration.ofSeconds(responseTimeoutSeconds))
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

	companion object {
		private const val HTTP_OK = 200
		private const val CONNECT_SECONDS = 10L

		/** A client for forwarding; the caller closes it. */
		fun newClient(): HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()

		/**
		 * The R50 decision on [trial] in one place: rerun for a rebuilt message that differs from the corpus hash, for
		 * an infrastructure failure before any model output ([failureBeforeOutput]), or for the run's own failure while
		 * the model had not [answered]; `null` keeps the trial (a model answer, empty or wrong, is never rerun).
		 */
		fun rerunReasonOf(
			trial: TrialRecord,
			failureBeforeOutput: String?,
			answered: Boolean
		): String? =
			when {
				!trial.messageMatches -> "message hash"
				failureBeforeOutput != null -> failureBeforeOutput
				trial.runFailure != null && !answered -> "run failure before model output: ${trial.runFailure}"
				else -> null
			}
	}
}
