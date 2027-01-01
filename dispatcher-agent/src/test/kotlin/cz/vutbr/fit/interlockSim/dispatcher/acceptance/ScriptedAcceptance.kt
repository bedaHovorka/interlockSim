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

import cz.vutbr.fit.interlockSim.dispatcher.ResettingServerSocketFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGrid
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatTurn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.Dispatcher as MockDispatcher

/**
 * The scripted parts of the acceptance harness's CI self-check (Issue #1631): models, machine-state commands, an
 * Ollama for the preflight's `/api/show` read and prewarm, and an `aiSweep` that writes run JSONs. No model runs.
 */
object ScriptedAcceptance {
	/** A scripted model with no infrastructure failure: it has answered once its first `/api/chat` turn returned. */
	abstract class ScriptedModel : AttemptModel {
		@Volatile
		final override var answered: Boolean = false
			private set
		override val failureBeforeOutput: String? = null
		override val failureAfterOutput: String? = null

		/** The reply body to [turn]. */
		protected abstract fun answer(turn: ChatTurn): String

		final override fun chat(turn: ChatTurn): String = answer(turn).also { answered = true }
	}

	/**
	 * A model that answers like a good dispatcher: a legal call (or a correction after a denial), then a renewal of the
	 * first route the message lists (with [renews]), then `no_op`s, then text; 3 calls per cycle. The renewal is the
	 * second legal action of a cycle, which item 4 asks of one cycle per cell (Issue #1828).
	 */
	class GoodModel(
		private val renews: Boolean = true
	) : ScriptedModel() {
		val requests: MutableList<String> = CopyOnWriteArrayList()
		private val ids = AtomicInteger()

		override fun answer(turn: ChatTurn): String {
			requests += turn.requestBody
			if (FORMAT in turn.requestBody) {
				val actions = listOfNotNull(bestCall(turn.lastContent), renewal(turn.lastContent))
				return reply(content = plan(actions + List(PLAN_ACTIONS - actions.size) { NO_OP }), thinking = THINKING)
			}
			val refused = turn.turnInCycle == 1 && "REFUSED" in turn.lastContent
			return when {
				turn.turnInCycle == 0 -> toolReply(bestCall(turn.cycleMessage) ?: NO_OP)
				refused -> toolReply(correction(turn))
				turn.turnInCycle >= TOOL_TURNS -> reply(content = "Done.", thinking = THINKING)
				"renew_route" in turn.lastContent -> toolReply(NO_OP)
				else -> toolReply(renewal(turn.cycleMessage) ?: NO_OP)
			}
		}

		private fun renewal(message: String): Pair<String, Map<String, String>>? =
			ROUTE.takeIf { renews }?.find(message)?.let { "renew_route" to mapOf("route" to it.groupValues[1]) }

		private fun toolReply(call: Pair<String, Map<String, String>>): String =
			reply(content = "", thinking = THINKING, toolCall = call, id = ids.incrementAndGet())
	}

	/**
	 * The good model with a sentence beside every call it makes after the first turn of a cycle: Koog alone ends the
	 * cycle at that text and never runs the call (Issue #1828); the V2 agent runs it (Issue #1830).
	 */
	class TextBesideCallsModel : ScriptedModel() {
		private val good = GoodModel()

		override fun answer(turn: ChatTurn): String {
			val reply = good.chat(turn)
			return if (turn.turnInCycle == 0) reply else reply.replace(""""content":""""", """"content":"One more step."""")
		}
	}

	/**
	 * A model that fails every item: it calls a tool outside the surface and writes a call into its content, never
	 * ends a cycle with text, answers no plan in the JSON-plan mode, overruns `num_ctx` and is cut by `num_predict`.
	 */
	class BadModel : ScriptedModel() {
		private val ids = AtomicInteger()

		override fun answer(turn: ChatTurn): String =
			if (FORMAT in turn.requestBody) {
				reply(content = "not a plan", promptEvalCount = OVER_CONTEXT, doneReason = "length")
			} else {
				reply(
					content = """set_route {"train": "Train #1", "target": "S1"}""",
					toolCall = "fly_train" to emptyMap(),
					id = ids.incrementAndGet(),
					promptEvalCount = OVER_CONTEXT,
					doneReason = "length"
				)
			}
	}

	/**
	 * A JSON-plan model whose plan the production parser refuses: three `no_op` actions, each with `reason: {}` (an
	 * object where the schema asks for a string). Stringified, the reason would read as the text `"{}"`.
	 */
	class ObjectReasonPlanModel : ScriptedModel() {
		override fun answer(turn: ChatTurn): String {
			val plan =
				buildJsonObject {
					put("reason", "scripted")
					put(
						"actions",
						buildJsonArray {
							repeat(PLAN_ACTIONS) {
								add(
									buildJsonObject {
										put("action", "no_op")
										putJsonObject("reason") {}
									}
								)
							}
						}
					)
				}
			return reply(content = plan.toString())
		}
	}

	/** A model whose every attempt fails in the transport before any output (an infrastructure failure, R50). */
	class TransportFailingModel : AttemptModel {
		val attempts = AtomicInteger()
		override val answered: Boolean = false
		override val failureBeforeOutput: String = "transport: java.net.ConnectException: Connection refused"
		override val failureAfterOutput: String? = null

		override fun chat(turn: ChatTurn): String {
			attempts.incrementAndGet()
			return "{}"
		}
	}

	/**
	 * A model whose first `/api/chat` turn the good model answers, and whose every later turn fails with HTTP 500, as
	 * [cz.vutbr.fit.interlockSim.dispatcher.trial.OllamaForwarding] notes it: a failure after model output (R50 keeps
	 * the trial).
	 */
	class FailsAfterOutputModel : AttemptModel {
		private val good = GoodModel()

		@Volatile
		override var answered: Boolean = false
			private set
		override val failureBeforeOutput: String? = null

		@Volatile
		override var failureAfterOutput: String? = null
			private set

		override fun chat(turn: ChatTurn): String {
			if (answered) {
				if (failureAfterOutput == null) failureAfterOutput = "HTTP 500 on /api/chat"
				return "{}"
			}
			return good.chat(turn).also { answered = true }
		}
	}

	/**
	 * A model that answers its first [answers] `/api/chat` turns as the good model and then stalls past any lock-step
	 * bound, so the run fails after model output (the trial server interrupts the stalled call when the run ends).
	 */
	class StallsAfterOutputModel(
		private val answers: Int
	) : ScriptedModel() {
		private val good = GoodModel()
		private val calls = AtomicInteger()

		override fun answer(turn: ChatTurn): String {
			if (calls.incrementAndGet() > answers) Thread.sleep(STALL_MILLIS)
			return good.chat(turn)
		}
	}

	/** A tool-calling model that answers every cycle with the text "Done." and calls no tool. */
	class DoneModel : ScriptedModel() {
		override fun answer(turn: ChatTurn): String = reply(content = "Done.")
	}

	/** Machine-state commands of a machine that passes; [ps] may be replaced to fail one check. */
	class Commands(
		private val ps: String = PS_ONE_MODEL,
		private val digest: String = DIGEST,
		/** Whether the machine also has qwen2.5 loaded and pulled: the run file of two models (Issue #1737). */
		private val withQwen: Boolean = false
	) : CommandRunner {
		override fun run(command: List<String>): CommandResult =
			when (command.joinToString(" ")) {
				"ollama ps" -> {
					CommandResult(0, if (withQwen) PS_TWO_MODELS else ps)
				}

				"ollama --version" -> {
					CommandResult(0, "ollama version is 0.40.9")
				}

				"ollama list" -> {
					CommandResult(
						0,
						"NAME                                  ID              SIZE      MODIFIED\n" +
							"$TAG    $digest    17 GB     2 days ago\n" +
							(if (withQwen) "$QWEN_TAG    $digest    5 GB      2 days ago\n" else "")
					)
				}

				else -> {
					if (command.firstOrNull() ==
						"nvidia-smi"
					) {
						CommandResult(0, "100.00, 100.00, 17000, 24576\n")
					} else {
						CommandResult(127, "unknown")
					}
				}
			}
	}

	/** An `aiSweep` that writes [perCell] run JSONs per grid, each ending with [endCause]. */
	class Sweep(
		private val perCell: Int = 3,
		private val endCause: RunEndCause? = RunEndCause.NATURAL_COMPLETION,
		/** What the last of the runs shows ([WiredRunFixtures.lateSilentSnapshot] and friends). */
		private val lateRun: LateRun = LateRun.NONE
	) : WiredRunner {
		/** What the last of [perCell] runs shows, for the item 8 verdicts. */
		enum class LateRun {
			NONE,
			SILENT,
			RAILWAY_REVIEW,
			BREAKER_OPEN
		}

		override fun run(
			grid: File,
			out: File
		): Int {
			val sweep = Json.decodeFromString(SweepGrid.serializer(), grid.readText())
			val store = DefaultRunSnapshotStore(out.toPath())
			val points = sweep.expand().take(perCell)
			points.forEach {
				val snapshot =
					if (it == points.last() && lateRun != LateRun.NONE) {
						when (lateRun) {
							LateRun.RAILWAY_REVIEW -> WiredRunFixtures.railwayReviewSnapshot(it.runId)
							LateRun.BREAKER_OPEN -> WiredRunFixtures.breakerOpenSnapshot(it.runId)
							else -> WiredRunFixtures.lateSilentSnapshot(it.runId)
						}
					} else {
						WiredRunFixtures.cleanSnapshot(it.runId, endCause)
					}
				store.write(snapshot)
			}
			return 0
		}
	}

	/**
	 * An `aiSweep` that resumes by run id like the real one (a run with a JSON under the output folder is skipped) and
	 * records a synthetic `CRASH` (no model output) for each of the grid's first [runs] runs on its first [crashes]
	 * attempts, and a natural end otherwise.
	 */
	class CrashingSweep(
		private val crashes: Int,
		private val runs: Int = Int.MAX_VALUE
	) : WiredRunner {
		private val attempts = mutableMapOf<String, Int>()

		override fun run(
			grid: File,
			out: File
		): Int {
			val sweep = Json.decodeFromString(SweepGrid.serializer(), grid.readText())
			val store = DefaultRunSnapshotStore(out.toPath())
			val existing = if (out.exists()) store.readAll(out.toPath()).map { it.runId }.toSet() else emptySet()
			val crashing =
				sweep
					.expand()
					.take(runs)
					.map { it.runId }
					.toSet()
			sweep.expand().filter { it.runId !in existing }.forEach {
				val attempt = attempts.merge(it.runId, 1, Int::plus)!!
				val cause = if (it.runId in crashing && attempt <= crashes) RunEndCause.CRASH else RunEndCause.NATURAL_COMPLETION
				store.write(WiredRunFixtures.cleanSnapshot(it.runId, cause))
			}
			return 0
		}
	}

	/**
	 * An Ollama that answers the preflight's `/api/show` (tools and thinking, the Modelfile's `num_predict` [numPredict])
	 * and the prewarm's `/api/generate` with [generateReply].
	 */
	fun ollama(
		numPredict: Int = SHIPPED_NUM_PREDICT,
		chatReply: String? = null,
		generateReply: String = """{"model":"$TAG","response":"","done":true,"load_duration":2500000000}"""
	): MockWebServer =
		MockWebServer().apply {
			serverSocketFactory = ResettingServerSocketFactory
			dispatcher =
				object : MockDispatcher() {
					override fun dispatch(request: RecordedRequest): MockResponse =
						when (request.path) {
							"/api/show" -> {
								json(
									"""{"modelfile":"FROM x\n","parameters":"${
										// qwen2.5 has no num_predict cap (its profile sets none); ThinkingCap has one.
										if (QWEN_TAG in request.body.peek().readUtf8()) "" else "num_predict $numPredict"
									}","capabilities":["completion","tools","thinking"]}"""
								)
							}

							"/api/chat" -> {
								chatReply?.let(::json) ?: MockResponse().setResponseCode(404)
							}

							"/api/generate" -> {
								json(generateReply)
							}

							else -> {
								MockResponse().setResponseCode(404)
							}
						}
				}
			start()
		}

	const val TAG: String = "thinkingcap-qwen-dispatcher:latest"
	const val QWEN_TAG: String = "qwen2.5:7b-instruct"
	const val DIGEST: String = "0123456789ab"

	/** The `num_predict` the ThinkingCap profile expects of its Modelfile. */
	const val SHIPPED_NUM_PREDICT: Int = 8192
	const val PS_ONE_MODEL: String =
		"NAME                                  ID              SIZE     PROCESSOR    CONTEXT    UNTIL\n" +
			"$TAG    0123456789ab    20 GB    100% GPU     16384      4 minutes from now\n"
	const val PS_TWO_MODELS: String =
		PS_ONE_MODEL +
			"qwen2.5:7b-instruct                   845dbda0ea48    6 GB     100% GPU     16384      4 minutes from now\n"

	private const val STALL_MILLIS = 600_000L
	private const val FORMAT = "\"format\""
	private const val TOOL_TURNS = 3
	private const val PLAN_ACTIONS = 3
	private const val OVER_CONTEXT = 25_000
	private const val THINKING = "I check the trains and the offered routes."
	private val NO_OP: Pair<String, Map<String, String>> = "no_op" to emptyMap()
	private val HOP = Regex("""- (Train #\d+) \(active\)[^\n]*?set_route target "([^"]+)"""")
	private val ROUTE = Regex("""(?m)^- (R\d+) Train #""")
	private val QUEUED = Regex("""- (Train #\d+) \(queued\)""")

	/** After a denial: the offered `via` of an ambiguous target, else the message's best call. */
	private fun correction(turn: ChatTurn): Pair<String, Map<String, String>> {
		val call = bestCall(turn.cycleMessage) ?: return NO_OP
		val via = VIA.find(turn.lastContent)?.groupValues?.get(1) ?: return call
		return call.first to (call.second + ("via" to via))
	}

	private val VIA = Regex("""AMBIGUOUS_TARGET.*?try: ([^,\s]+)""")

	/** The NEXT SECTION of the first train the message offers one, else an approval of the first queued train. */
	private fun bestCall(message: String): Pair<String, Map<String, String>>? =
		HOP.find(message)?.destructured?.let { (train, target) -> "set_route" to mapOf("train" to train, "target" to target) }
			?: QUEUED
				.find(message)
				?.groupValues
				?.get(1)
				?.let { "approve_train" to mapOf("trainId" to it) }

	private fun plan(actions: List<Pair<String, Map<String, String>>>): String =
		buildJsonObject {
			put("reason", "scripted")
			put(
				"actions",
				buildJsonArray {
					actions.forEach { (tool, args) ->
						add(
							buildJsonObject {
								put("action", tool)
								args.forEach { (k, v) -> put(k, v) }
							}
						)
					}
				}
			)
		}.toString()

	@Suppress("LongParameterList")
	private fun reply(
		content: String,
		thinking: String? = null,
		toolCall: Pair<String, Map<String, String>>? = null,
		id: Int = 0,
		promptEvalCount: Int = PROMPT_EVAL_COUNT,
		doneReason: String = "stop"
	): String =
		buildJsonObject {
			put("model", TAG)
			putJsonObject("message") {
				put("role", "assistant")
				put("content", content)
				thinking?.let { put("thinking", it) }
				toolCall?.let { (name, args) ->
					put(
						"tool_calls",
						buildJsonArray {
							add(
								buildJsonObject {
									put("id", "c$id")
									putJsonObject("function") {
										put("name", name)
										putJsonObject("arguments") { args.forEach { (k, v) -> put(k, v) } }
									}
								}
							)
						}
					)
				}
			}
			put("done", true)
			put("done_reason", doneReason)
			put("prompt_eval_count", promptEvalCount)
			put("eval_count", EVAL_COUNT)
			put("prompt_eval_duration", PROMPT_EVAL_NANOS)
			put("eval_duration", EVAL_NANOS)
			put("load_duration", 0)
		}.toString()

	private const val PROMPT_EVAL_COUNT = 900
	private const val EVAL_COUNT = 40
	private const val PROMPT_EVAL_NANOS = 300_000_000L
	private const val EVAL_NANOS = 1_500_000_000L

	private fun json(body: String): MockResponse =
		MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(body)
}
