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

import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatTurn
import cz.vutbr.fit.interlockSim.dispatcher.trial.ModelBackend
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRun
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The model of the acceptance test (Issue #1631): it forwards each request of the trial's model server to the Ollama
 * at [endpoint] unchanged and returns Ollama's own reply body, so every recorded fact is Ollama's. A transport error
 * or an HTTP failure is noted in [infraFailure] (R50: rerun); a model answer, empty or wrong, is returned as it came.
 */
class ForwardingModel(
	private val endpoint: String
) : ModelBackend {
	@Volatile
	var infraFailure: String? = null
		private set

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
					.newBuilder(URI.create(endpoint.trimEnd('/') + path))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(body))
					.build()
			val response = client.send(request, HttpResponse.BodyHandlers.ofString())
			if (response.statusCode() != HTTP_OK && infraFailure == null) infraFailure = "HTTP ${response.statusCode()} on $path"
			response.body()
		} catch (e: IOException) {
			if (infraFailure == null) infraFailure = "transport: $e"
			"{}"
		}

	private companion object {
		const val HTTP_OK = 200
		const val CONNECT_SECONDS = 10L
	}
}
