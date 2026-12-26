/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

/**
 * A scripted tool-calling model for [MockOllamaServer.chatReply] (Issue #1621): it reads the cycle message of each
 * `/api/chat` request and acts as the system prompt asks, one tool call per reply. It approves the queued trains up
 * to the active-train cap, then requests each NEXT SECTION offered to an active train, copying the train id and the
 * endpoint names verbatim, and ends the tick with a plain-text answer once its plan is done (at most
 * [ACTION_BUDGET] actions, the per-tick budget of the prompt). The calls already made in a cycle are the assistant
 * tool calls after the last cycle message of the request, so one cycle's tool loop is followed across its requests.
 *
 * It parses the raw request JSON with patterns (no JSON library in these test sources): the cycle message reaches
 * it JSON-escaped, so its line breaks are the two characters `\n` and its quotes are `\"`.
 */
object ScriptedOllamaModel {
	private const val CYCLE_MARK = "Dispatch cycle at simTime="
	private const val TOOLS_KEY = "],\"tools\":"
	private const val ACTION_BUDGET = 3

	/** The model tag the scripted replies name; a test that wires a model profile takes the profile of this tag. */
	const val MODEL = "qwen2.5:7b-instruct"
	private val TOOL_CALL = Regex("\"tool_calls\"")
	private val ACTIVE = Regex("""Active \(approved\) trains right now: (\d+) / (\d+)""")
	private val QUEUED = Regex("""- (Train #\d+) \(queued\)""")
	private val HOP =
		Regex(
			"""- (Train #\d+) \(active\)(?:(?!\\n).)*?NEXT SECTION to reserve: """ +
				"""from \\"([^\\]+)\\" to \\"([^\\]+)\\""""
		)

	/** The reply body to the `/api/chat` request [requestBody]. */
	fun reply(requestBody: String): String {
		val messages = requestBody.substringBefore(TOOLS_KEY)
		val cycleAt = messages.lastIndexOf(CYCLE_MARK)
		if (cycleAt < 0) return MockOllamaServer.CHAT_REPLY
		val sinceCycle = messages.substring(cycleAt)
		val callsMade = TOOL_CALL.findAll(sinceCycle).count()
		val plan = planFor(sinceCycle.substringBefore("\"}"))
		return plan.getOrNull(callsMade) ?: MockOllamaServer.CHAT_REPLY
	}

	private fun planFor(cycleMessage: String): List<String> {
		val (active, cap) = ACTIVE.find(cycleMessage)?.destructured ?: return emptyList()
		val approvals =
			QUEUED
				.findAll(cycleMessage)
				.take(cap.toInt() - active.toInt())
				.map { toolCall("approve_train", "\"trainId\":\"${it.groupValues[1]}\"") }
		val routes =
			HOP.findAll(cycleMessage).map {
				val (train, from, to) = it.destructured
				toolCall(
					"request_route",
					"\"trainName\":\"$train\",\"fromEndpointName\":\"$from\",\"toEndpointName\":\"$to\""
				)
			}
		return (approvals + routes).take(ACTION_BUDGET).toList()
	}

	private fun toolCall(
		name: String,
		arguments: String
	): String =
		"""{"model":"$MODEL","message":{"role":"assistant","content":"","tool_calls":[{"function":""" +
			"""{"name":"$name","arguments":{$arguments}}}]},"done":true,"done_reason":"stop",""" +
			""""prompt_eval_count":900,"eval_count":5}"""
}
