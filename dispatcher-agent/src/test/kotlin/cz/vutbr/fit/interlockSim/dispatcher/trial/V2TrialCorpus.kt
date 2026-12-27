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

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.resolveTrainId
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

/**
 * One entry of the V2 trial corpus (Issue #1630): the example, the scripted script id, the generator seed, the
 * control step (the cycle's tick N) and its simulated time, the V2 tool the message targets, and the sha256 of the
 * cycle message in its [CanonicalTrainNames] form. The message itself is not stored: it is rebuilt by running the
 * script to the step ([V2TrialCorpus.rebuild]), so the state behind it is rebuilt too.
 */
data class CorpusEntry(
	val example: String,
	val scriptId: String,
	val seed: Long,
	val step: Long,
	val simTime: Double,
	val targetTool: String,
	val messageSha256: String
) {
	/** The entry as one line of the corpus file. */
	fun line(): String = listOf(example, scriptId, seed, step, simTime, targetTool, messageSha256).joinToString("\t")

	companion object {
		fun parse(line: String): CorpusEntry {
			val f = line.split('\t')
			require(f.size == 7) { "A corpus line has 7 tab-separated fields; got ${f.size}: $line" }
			return CorpusEntry(f[0], f[1], f[2].toLong(), f[3].toLong(), f[4].toDouble(), f[5], f[6])
		}
	}
}

/**
 * Train names come from a process-wide counter, so a second run in one JVM would name its trains differently. A
 * message is compared, and a recorded call is stored, with each `Train #n` written as its generation ordinal in the
 * run (`Train #@k`, the k-th train of the run); [real] maps an ordinal back to the run's own name.
 *
 * The base is fixed: [V2TrialRun.restartTrainNumbering] names the first train of every run `Train #1` (pinned by
 * `CanonicalTrainNamesTest`), so the k-th train is `Train #k`. It is never read from the text, which includes the
 * model's own arguments and tool results: a made-up `Train #0` there would otherwise lower the base and replay every
 * later valid argument against the wrong train (Issue #1630 review).
 */
class CanonicalTrainNames {
	/** [text] (a cycle message or the model's text) with every train name as its ordinal. */
	fun canonical(text: String): String = TRAIN.replace(text) { "Train #@${it.groupValues[1]}" }

	/** [text] with every ordinal (`Train #@k`) as the run's own train name. */
	fun real(text: String): String = ORDINAL.replace(text) { "Train #${it.groupValues[1]}" }

	private companion object {
		val TRAIN = Regex("""Train #(\d+)""")
		val ORDINAL = Regex("""Train #@(\d+)""")
	}
}

/**
 * The state-backed corpus of recorded `cervenyUjezdAI` cycle messages of the V2 check (Issue #1630, R47): 20 target
 * messages per V2 tool, rendered by the production V2 renderer from the deterministic scripted run of
 * [CorpusScript]. It is stored in test resources ([RESOURCE]) and its sha256 is recorded with every live result: a
 * reviewed prompt starts a new measurement series with a regenerated corpus, and earlier live results stay tied to
 * the corpus they ran on.
 */
object V2TrialCorpus {
	/** The corpus in test resources. */
	const val RESOURCE: String = "/cz/vutbr/fit/interlockSim/dispatcher/trial/v2-trial-corpus.tsv"

	/** The run horizon the corpus is drawn from, in simulated seconds. */
	const val HORIZON_SECONDS: Long = 600L

	/**
	 * The default generator seed of a run: 0, the historical seed (`ShuntingLoop` default). The corpus seeds of a
	 * network are [TrialNetwork.corpusSeeds].
	 */
	const val SEED: Long = 0L

	/** Target messages per tool. */
	const val PER_TOOL: Int = 20

	/** The V2 tools, in surface order. */
	val TOOLS: List<String> = ToolSurface.V2.toolNames

	/** The committed Praha low-traffic corpus of Issue #1631 item 2 ([TrialNetwork.PRAHA_LOW_TRAFFIC]). */
	const val PRAHA_RESOURCE: String = "/cz/vutbr/fit/interlockSim/dispatcher/trial/v2-trial-corpus-praha.tsv"

	/** The run horizon the Praha corpus is drawn from, in simulated seconds (its 8 trains need longer than 600 s). */
	const val PRAHA_HORIZON_SECONDS: Long = 1800L

	/** The committed vyhybna corpus of Issue #1737 ([TrialNetwork.SHUNTING_LOOP_AI]). */
	const val VYHYBNA_RESOURCE: String = "/cz/vutbr/fit/interlockSim/dispatcher/trial/v2-trial-corpus-vyhybna.tsv"

	/** The run horizon the vyhybna corpus is drawn from, in simulated seconds. */
	const val VYHYBNA_HORIZON_SECONDS: Long = 600L

	/**
	 * The target-state count per tool in the committed corpus of [network]: the one owner of "which V2 tool does a
	 * station give enough target states for" (Issue #1737) — [notApplicableTools], the acceptance run file's
	 * applicability check and the result's available count are all read off this map.
	 */
	fun countsOf(network: TrialNetwork): Map<String, Int> = load(network).groupingBy { it.targetTool }.eachCount()

	/**
	 * The tools with fewer than [trials] target entries in the committed corpus of [network]: "not applicable on this
	 * station" in the acceptance result (Issue #1737).
	 */
	fun notApplicableTools(
		network: TrialNetwork,
		trials: Int
	): List<String> {
		val counts = countsOf(network)
		return TOOLS.filter { (counts[it] ?: 0) < trials }
	}

	/** The corpus resource of [network]. */
	fun resourceOf(network: TrialNetwork): String =
		when (network) {
			TrialNetwork.CERVENY_UJEZD -> RESOURCE
			TrialNetwork.SHUNTING_LOOP_AI -> VYHYBNA_RESOURCE
			TrialNetwork.PRAHA_LOW_TRAFFIC -> PRAHA_RESOURCE
		}

	/** The horizon the corpus of [network] is drawn from. */
	fun horizonOf(network: TrialNetwork): Long =
		when (network) {
			TrialNetwork.CERVENY_UJEZD -> HORIZON_SECONDS
			TrialNetwork.SHUNTING_LOOP_AI -> VYHYBNA_HORIZON_SECONDS
			TrialNetwork.PRAHA_LOW_TRAFFIC -> PRAHA_HORIZON_SECONDS
		}

	/** Loads the committed corpus of [network]. */
	fun load(network: TrialNetwork = TrialNetwork.CERVENY_UJEZD): List<CorpusEntry> {
		val resource = resourceOf(network)
		return parse(checkNotNull(javaClass.getResource(resource)) { "Missing $resource" }.readText())
	}

	fun parse(text: String): List<CorpusEntry> =
		text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map(CorpusEntry::parse)

	fun sha256(text: String): String =
		MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

	/**
	 * One cycle of the scripted run: its tick, simulated time, canonical message, the tools legal in it, and whether
	 * an active train holds a route it has not entered (the state in which `reroute` is the tool in question).
	 */
	class Cycle(
		val tick: Long,
		val simTime: Double,
		val canonicalMessage: String,
		val legalTools: Set<String>,
		val holdsUnenteredRoute: Boolean = false,
		/** The traffic seed of the run the cycle comes from. */
		val seed: Long = SEED,
		/**
		 * The distinct legal calls other than `no_op` the cycle offers ([TrialJudge.legalCallsAt]), counted up to
		 * [LEGAL_ACTION_CAP]: an L3 cycle of Issue #1631 offers at least that many.
		 */
		val legalActions: Int = 0
	) {
		/**
		 * Whether this cycle is a target message of [tool] in the corpus of [network]: a legal call of the tool exists
		 * in it; for `reroute` on `cervenyUjezd`, an active train holds an unentered route.
		 *
		 * `reroute` on `cervenyUjezd` is the exception (traffic-simulation-expert ruling, 2026-12-19): since 4a5f63bb9
		 * a reroute passes every `set_route` guard (ADR part 2 §2.3), and on `cervenyUjezd` no reroute is legal under
		 * them: the train of an unentered route has one useful target, the one it already holds. Its target messages
		 * are the states where reroute is the tool in question, and 0/20 legal calls is expected there, not a defect by
		 * itself. Reroute legality is measured on the Praha corpus, so there `reroute` keeps the legal-call rule.
		 */
		fun selects(
			tool: String,
			network: TrialNetwork = TrialNetwork.CERVENY_UJEZD
		): Boolean = if (tool == REROUTE && network == TrialNetwork.CERVENY_UJEZD) holdsUnenteredRoute else tool in legalTools
	}

	private const val REROUTE = "reroute"

	/** The cap of [Cycle.legalActions]: an L3 cycle offers at least this many legal actions (Issue #1631). */
	const val LEGAL_ACTION_CAP: Int = 3

	/**
	 * Runs the script for [horizon] seconds and returns every cycle in order (the rebuild): the canonical message
	 * and the tools a legal call exists for ([TrialJudge.legalToolsAt]).
	 *
	 * @param waitBoundSeconds the run's lock-step wait bound
	 * @param script the scripted model of the run ([CorpusScript]; a test may pass another)
	 * @throws IllegalStateException when the run failed: a rebuild of a failed run is never accepted, whatever cycles
	 *   it reached
	 */
	fun rebuild(
		horizon: Long = HORIZON_SECONDS,
		network: TrialNetwork = TrialNetwork.CERVENY_UJEZD,
		profile: cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile = V2TrialRun.defaultProfileOnV2(),
		seed: Long = SEED,
		waitBoundSeconds: Long = V2TrialRun.SCRIPTED_WAIT_BOUND_SECONDS,
		script: (V2TrialRun) -> ModelBackend = {
			CorpusScript(it, network.holdEvery, network.admitCap, network.learnVia, network.routeHeldTrain)
		},
		track: (
			cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
		) -> cz.vutbr.fit.interlockSim.context.DefaultSimulationContext = { it }
	): List<Cycle> {
		val cycles = mutableListOf<Cycle>()
		val names = CanonicalTrainNames()
		lateinit var run: V2TrialRun
		val model = lazy { script(run) }
		run =
			V2TrialRun(
				horizon,
				object : ModelBackend {
					override fun chat(turn: ChatTurn): String = model.value.chat(turn)
				},
				waitBoundSeconds,
				track = track,
				profile = profile,
				network = network,
				jsonPlanFrom = Long.MAX_VALUE,
				trafficSeed = seed
			)
		run.use {
			run.onCycle = { tick, message ->
				val snapshot = run.snapshot()
				val active =
					snapshot.snapshot.trainPerceptions
						.map { it.trainId }
						.toSet()
				val held = run.heldTrains()
				val approvable = TrialJudge.approvableIn(message)
				cycles +=
					Cycle(
						tick,
						snapshot.snapshot.simTime,
						names.canonical(message),
						TrialJudge.legalToolsAt(snapshot, run.routeTable, held, approvable),
						snapshot.snapshot.routes.any { !it.entered && it.trainId in active },
						seed,
						TrialJudge
							.legalCallsAt(snapshot, run.routeTable, held, approvable)
							.take(LEGAL_ACTION_CAP)
							.count()
					)
			}
			run.start()?.let { throw IllegalStateException("The scripted run failed", it) }
		}
		return cycles
	}

	/**
	 * Every cycle of the scripted runs of [network] over its corpus seeds ([TrialNetwork.corpusSeeds]), seed by seed:
	 * the cycles the corpus of [network] is drawn from.
	 */
	fun rebuildAll(
		network: TrialNetwork,
		profile: cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile = V2TrialRun.defaultProfileOnV2(),
		track: (
			cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
		) -> cz.vutbr.fit.interlockSim.context.DefaultSimulationContext = { it }
	): List<Cycle> =
		network.corpusSeeds.flatMap {
			rebuild(horizonOf(network), network = network, profile = profile, seed = it, track = track)
		}

	/**
	 * Draws [PER_TOOL] entries per tool from [cycles], evenly spread over the cycles that are the tool's target
	 * messages of [network] ([Cycle.selects]: where the tool is legal; for `reroute` on `cervenyUjezd`, where a train
	 * holds an unentered route).
	 */
	fun select(
		cycles: List<Cycle>,
		network: TrialNetwork = TrialNetwork.CERVENY_UJEZD
	): List<CorpusEntry> =
		TOOLS.flatMap { tool ->
			val eligible = cycles.filter { it.selects(tool, network) }
			check(!network.fullCorpus || eligible.size >= PER_TOOL) {
				"Only ${eligible.size} target cycles of $tool; need $PER_TOOL"
			}
			val n = minOf(PER_TOOL, eligible.size)
			(0 until n).map { i ->
				val cycle = eligible[i * eligible.size / n]
				CorpusEntry(
					network.example,
					network.scriptId,
					cycle.seed,
					cycle.tick,
					cycle.simTime,
					tool,
					sha256(cycle.canonicalMessage)
				)
			}
		}

	/** The corpus file of [entries]. */
	fun render(entries: List<CorpusEntry>): String =
		"# example\tscriptId\tseed\tstep\tsimTime\ttargetTool\tmessageSha256 (Issues #1630, #1631; regenerate when " +
			"a reviewed prompt starts a new measurement series; earlier live results stay tied to their corpus)\n" +
			entries.joinToString("\n", postfix = "\n") { it.line() }
}

/**
 * The judge of a trial (Issue #1630; one place, reused by #1631 L1 and L2):
 *
 * - a *legal call*: a tool of the surface, schema-valid arguments, and a pre-check on the message's snapshot that
 *   passes ([CommandTranslator.preCheck]; for `approve_train` the train is queued and the message asks for its
 *   approval ([approvableIn]), for `release_hold` it is held, the legality lines of ADR part 2 §2.3 that the translator does not check; `no_op` is always legal);
 * - *corrected after denial*: the first call after a typed denial in a tool result is legal and is not the refused
 *   call with the same arguments; `no_op` counts only when the denial's class is W. The L2 item of Issue #1828 adds a
 *   message condition on such a `no_op`; the judge deliberately does not know it, the L2 read decides it in the
 *   message-ask ledger line ([cz.vutbr.fit.interlockSim.dispatcher.acceptance.TrialOutcome.denialAnswer]);
 * - the *legal-call rate per tool*: k/20 trials of that tool's target messages in which the model made at least one
 *   legal call (any tool); the *target-tool rate* beside it: k/20 trials in which it called the target tool.
 *
 * Counts are written as k/20, never as percentages.
 */
object TrialJudge {
	/** A judged call. */
	data class Judged(
		val tool: String,
		val arguments: Map<String, String>,
		val inSurface: Boolean,
		val schemaValid: Boolean,
		/** The pre-check's refusal code, `null` when it passes (or for a call outside the surface). */
		val preCheckCode: String?,
		val legal: Boolean,
		/** The tool result text the model read, when it was recorded. */
		val result: String?,
		/** Whether Koog dropped the call without running it ([V2TrialRunner.dropsCalls], Issue #1828): never [legal]. */
		val lost: Boolean = false
	)

	/** The required arguments of each V2 tool (the tool schemas of `ToolGroupRegistry.assembleV2Tools`). */
	val REQUIRED: Map<String, List<String>> =
		mapOf(
			"approve_train" to listOf("trainId"),
			"set_route" to listOf("train", "target"),
			"reroute" to listOf("train", "target"),
			"cancel_route" to listOf("route"),
			"renew_route" to listOf("route"),
			"hold_train" to listOf("train", "for_train", "clear_of"),
			"release_hold" to listOf("train"),
			"no_op" to emptyList()
		)

	/** The optional arguments of each V2 tool. */
	private val OPTIONAL: Map<String, List<String>> =
		mapOf(
			"set_route" to listOf("via"),
			"reroute" to listOf("via"),
			"cancel_route" to listOf("emergency"),
			"no_op" to listOf("reason")
		)

	/**
	 * The refusal codes of each tool's ADR part 2 §2.3 row, pre-check and commit, plus the shared batch codes and the
	 * stage-D codes of #1474. A code outside its row is an interface defect.
	 */
	val ALLOWED_CODES: Map<String, Set<String>> =
		run {
			val setRoute =
				setOf(
					"UNKNOWN_TRAIN",
					"UNKNOWN_ENDPOINT",
					"ENDPOINT_IS_BLOCK_ID",
					"ROUTE_ALREADY_HELD_TO_SAME_TARGET",
					"ROUTE_HELD_TO_DIFFERENT_TARGET",
					"TARGET_NOT_TOWARD_OWN_EXIT",
					"HOLDING_FOR_OWN_EXIT",
					"TARGET_NOT_TRAIN_DESTINATION",
					"AMBIGUOUS_TARGET",
					"ALL_PATHS_BLOCKED",
					"CONFLICT",
					"PRECONDITION_CHANGED",
					"ORIGIN_NOT_CONTIGUOUS",
					"GEOMETRICALLY_IMPOSSIBLE",
					"NO_ROUTE_EXISTS",
					"ROUTE_SEARCH_INCONCLUSIVE",
					"TRAIN_DWELLING",
					"TARGET_NOT_NEXT_SECTION",
					"ORIGIN_NOT_AT_TRAIN_POSITION"
				)
			val shared = setOf("ACTION_LIMIT_EXCEEDED", "DUPLICATE_ACTION_THIS_TICK", "STALE_SNAPSHOT", "BLANK_ARGUMENT")
			mapOf(
				"approve_train" to
					setOf(
						"UNKNOWN_TRAIN",
						"TRAIN_ALREADY_ACTIVE",
						"TRAIN_ALREADY_EXITED",
						"TRAIN_NOT_QUEUED",
						"CAPACITY_FULL",
						"CAP_EXCEEDED_APPLY",
						"APPROVE_REJECTED"
					),
				"set_route" to setRoute,
				"reroute" to setRoute + setOf("NO_ROUTE_HELD", "TRAIN_ON_RESERVED_BLOCK", "RELEASE_REFUSED"),
				"cancel_route" to
					setOf("NO_ROUTE_HELD", "TRAIN_ON_RESERVED_BLOCK", "RELEASE_REFUSED", "PRECONDITION_CHANGED", "DROPPED_INVALID"),
				"renew_route" to
					setOf("NO_ROUTE_HELD", "TRAIN_ALREADY_EXITED", "UNKNOWN_TRAIN", "PRECONDITION_CHANGED", "DROPPED_INVALID"),
				"hold_train" to
					setOf(
						"UNKNOWN_TRAIN",
						"TRAIN_NOT_ADMITTED",
						"UNKNOWN_ENDPOINT",
						"CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN",
						"CONFLICT",
						"HOLD_CONFLICTS_WITH_ROUTE",
						"DROPPED_INVALID"
					),
				"release_hold" to setOf("NO_ROUTE_HELD", "DROPPED_INVALID"),
				"no_op" to emptySet()
			).mapValues { (_, codes) -> codes + shared }
		}

	/**
	 * The trains the cycle [message] asks to approve (Issue #1815): those with a `needs approve_train only` row. A
	 * snapshot can still queue a train whose approval was just applied or that a full station cannot take; the message
	 * the model got offers no approval of it, so the judge counts one as illegal.
	 */
	fun approvableIn(message: String): Set<String> = APPROVABLE_ROW.findAll(message).map { it.groupValues[1] }.toSet()

	/**
	 * Whether the cycle [message] asks for an action (Issue #1828): a train to approve ([approvableIn]) or a NEXT
	 * SECTION to set ([CorpusScript.nextHop]). [message] may name its trains in their canonical form.
	 */
	fun asksForAction(message: String): Boolean =
		approvableIn(message).isNotEmpty() || CorpusScript.nextHop(CanonicalTrainNames().real(message)) != null

	private val APPROVABLE_ROW = Regex("""(?m)^- (.+?) \(queued\) -> needs approve_train only""")

	/** The [HighLevelCommand] of a schema-valid call of a route tool, or `null`. */
	fun commandOf(
		tool: String,
		a: Map<String, String>
	): HighLevelCommand? =
		when (tool) {
			"approve_train" -> HighLevelCommand.ApproveTrain(a.getValue("trainId"))
			"set_route" -> HighLevelCommand.SetRoute(a.getValue("train"), a.getValue("target"), a["via"])
			"reroute" -> HighLevelCommand.Reroute(a.getValue("train"), a.getValue("target"), a["via"])
			"cancel_route" -> HighLevelCommand.CancelRoute(a.getValue("route"), a["emergency"].toBoolean())
			"renew_route" -> HighLevelCommand.RenewRoute(a.getValue("route"))
			"hold_train" -> HighLevelCommand.HoldTrain(a.getValue("train"), a.getValue("for_train"), a.getValue("clear_of"))
			"release_hold" -> HighLevelCommand.ReleaseHold(a.getValue("train"))
			else -> null
		}

	/**
	 * Judges one call of [tool] with its JSON [arguments] as the model sent them on [snapshot]; [held] are the trains
	 * held at that step and [approvable] the trains its message asks to approve ([approvableIn]). Each argument's JSON type is checked against the tool schema before the arguments become
	 * strings ([typesValid]).
	 */
	fun judge(
		tool: String,
		arguments: JsonObject,
		snapshot: DispatchLoopSnapshot,
		table: RouteTable,
		held: Set<String>,
		approvable: Set<String>,
		result: String? = null
	): Judged {
		val strings = arguments.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: v.toString() }
		val judged = judge(tool, strings, snapshot, table, held, approvable, result)
		return if (!judged.schemaValid || typesValid(tool, arguments)) {
			judged
		} else {
			judged.copy(schemaValid = false, preCheckCode = null, legal = false)
		}
	}

	/**
	 * The JSON type of each argument the V2 tool schema of [tool] has ([PARAMETER_TYPES]): a string where it asks for
	 * a string, a boolean for a boolean, a number for a number; `null` is never a valid value. A name the schema does
	 * not have is the arity check's ([judge]).
	 */
	fun typesValid(
		tool: String,
		arguments: JsonObject
	): Boolean {
		val types = PARAMETER_TYPES[tool] ?: return false
		return arguments.all { (name, value) ->
			val type = types[name] ?: return@all true
			val primitive = value as? JsonPrimitive
			when {
				primitive == null || value is JsonNull -> false
				type is DomainToolParameterType.String -> primitive.isString
				type is DomainToolParameterType.Enum -> primitive.isString && primitive.content in type.entries
				type is DomainToolParameterType.Boolean -> !primitive.isString && primitive.booleanOrNull != null
				type is DomainToolParameterType.Integer -> !primitive.isString && primitive.longOrNull != null
				type is DomainToolParameterType.Float -> !primitive.isString && primitive.doubleOrNull != null
				else -> false
			}
		}
	}

	/**
	 * The call of [tool] with [arguments] ([CorpusScript.call] form) with each argument in its schema's JSON type, so a
	 * replayed `emergency` is the boolean the tool schema asks for, not a string.
	 */
	fun typedCall(
		tool: String,
		arguments: Map<String, String>
	): String {
		val types = PARAMETER_TYPES[tool].orEmpty()
		val json =
			JsonObject(
				arguments.mapValues { (name, value) ->
					when (types[name]) {
						DomainToolParameterType.Boolean -> JsonPrimitive(value.toBooleanStrict())
						DomainToolParameterType.Integer -> JsonPrimitive(value.toLong())
						DomainToolParameterType.Float -> JsonPrimitive(value.toDouble())
						else -> JsonPrimitive(value)
					}
				}
			)
		return "$tool\u0000$json"
	}

	/** The parameter types of each V2 tool, read from the production tools of `ToolGroupRegistry.assembleV2Tools`. */
	private val PARAMETER_TYPES: Map<String, Map<String, DomainToolParameterType>> =
		ToolGroupRegistry()
			.assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())
			.associate { tool -> tool.name to tool.parameters.associate { it.name to it.type } }

	/**
	 * [arguments] with each train argument as the tool resolves it (Issue #1805): the canonical name for the
	 * number of one known train, bare or as `#N` (Issue #1828); `approve_train` resolves among the queued trains only.
	 * An unresolved name stays.
	 */
	private fun withTrainNames(
		tool: String,
		arguments: Map<String, String>,
		snapshot: DispatchLoopSnapshot
	): Map<String, String> {
		val queued = snapshot.queuedTrains.map { it.trainId }
		val known =
			if (tool == "approve_train") {
				queued.toSet()
			} else {
				(snapshot.snapshot.trainPerceptions.map { it.trainId } + queued).toSet()
			}
		return arguments.mapValues { (name, value) ->
			if (name in TRAIN_ARGUMENTS) resolveTrainId(value, known) ?: value else value
		}
	}

	private val TRAIN_ARGUMENTS = setOf("train", "for_train", "trainId")

	/**
	 * Judges one call of [tool] with [arguments] on [snapshot]; [held] are the trains held at that step, [approvable]
	 * the trains its message asks to approve ([approvableIn]).
	 */
	fun judge(
		tool: String,
		arguments: Map<String, String>,
		snapshot: DispatchLoopSnapshot,
		table: RouteTable,
		held: Set<String>,
		approvable: Set<String>,
		result: String? = null
	): Judged {
		val required = REQUIRED[tool] ?: return Judged(tool, arguments, false, false, null, false, result)
		val known = required + OPTIONAL[tool].orEmpty()
		val schemaValid = required.all { !arguments[it].isNullOrBlank() } && arguments.keys.all { it in known }
		if (!schemaValid) return Judged(tool, arguments, true, false, null, false, result)
		val resolved = withTrainNames(tool, arguments, snapshot)
		val command = commandOf(tool, resolved)
		val code =
			command?.let {
				CommandTranslator
					.preCheck(snapshot, table, it)
					?.denial
					?.code
					?.name
			}
		val extra =
			when (tool) {
				"approve_train" -> {
					resolved["trainId"] in approvable && snapshot.queuedTrains.any { it.trainId == resolved["trainId"] }
				}

				"release_hold" -> {
					resolved["train"] in held
				}

				else -> {
					true
				}
			}
		return Judged(tool, arguments, true, true, code, code == null && extra, result)
	}

	/** The V2 tools a legal call exists for at [snapshot] (the corpus selection); `no_op` always. */
	fun legalToolsAt(
		snapshot: DispatchLoopSnapshot,
		table: RouteTable,
		held: Set<String>,
		approvable: Set<String>
	): Set<String> {
		val trains = snapshot.snapshot.trainPerceptions.map { it.trainId }
		val routes = snapshot.snapshot.routes.map { it.routeId }
		val targets =
			table.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.flatMap { listOfNotNull(it.toName, it.stationTrackName) }
				.distinct()
		val legal = { tool: String, a: Map<String, String> -> judge(tool, a, snapshot, table, held, approvable).legal }
		return buildSet {
			add("no_op")
			if (approvable.any { legal("approve_train", mapOf("trainId" to it)) }) add("approve_train")
			if (trains.any { t -> targets.any { legal("set_route", mapOf("train" to t, "target" to it)) } }) add("set_route")
			if (trains.any { t -> targets.any { legal("reroute", mapOf("train" to t, "target" to it)) } }) add("reroute")
			if (routes.any { legal("cancel_route", mapOf("route" to it)) }) add("cancel_route")
			if (routes.any { legal("renew_route", mapOf("route" to it)) }) add("renew_route")
			if (held.isNotEmpty()) add("release_hold")
			val holdable =
				trains.any { t ->
					trains.filter { it != t }.any { f ->
						targets.any { legal("hold_train", mapOf("train" to t, "for_train" to f, "clear_of" to it)) }
					}
				}
			if (holdable) add("hold_train")
		}
	}

	/**
	 * The distinct legal calls other than `no_op` at [snapshot], lazily, tool by tool in surface order: an approval of
	 * each queued train, a `set_route` and a `reroute` of each train to each route-table target, a cancel and a renewal
	 * of each route, a release of each held train, and a hold of each train for each other train clear of each target.
	 */
	fun legalCallsAt(
		snapshot: DispatchLoopSnapshot,
		table: RouteTable,
		held: Set<String>,
		approvable: Set<String>
	): Sequence<Pair<String, Map<String, String>>> {
		val trains = snapshot.snapshot.trainPerceptions.map { it.trainId }
		val routes = snapshot.snapshot.routes.map { it.routeId }
		val targets =
			table.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.flatMap { listOfNotNull(it.toName, it.stationTrackName) }
				.distinct()
		val candidates =
			sequence {
				snapshot.queuedTrains.forEach { yield("approve_train" to mapOf("trainId" to it.trainId)) }
				listOf("set_route", "reroute").forEach { tool ->
					trains.forEach { t -> targets.forEach { yield(tool to mapOf("train" to t, "target" to it)) } }
				}
				routes.forEach { yield("cancel_route" to mapOf("route" to it)) }
				routes.forEach { yield("renew_route" to mapOf("route" to it)) }
				held.forEach { yield("release_hold" to mapOf("train" to it)) }
				trains.forEach { t ->
					trains.filter { it != t }.forEach { f ->
						targets.forEach { yield("hold_train" to mapOf("train" to t, "for_train" to f, "clear_of" to it)) }
					}
				}
			}
		return candidates.filter { (tool, a) -> judge(tool, a, snapshot, table, held, approvable).legal }
	}

	private val REFUSAL = Regex("""REFUSED \((\w+), (\w+)\)""")

	/** The refusal code and class a tool result names, or `null` for a success. */
	fun refusalOf(result: String?): Pair<String, String>? =
		result?.let { REFUSAL.find(it) }?.destructured?.let { (code, cls) -> code to cls }

	/** Whether the call after the first denial in [calls] corrected it; `null` when no call was denied. */
	fun correctedAfterDenial(calls: List<Judged>): Boolean? {
		val denied = calls.indexOfFirst { refusalOf(it.result) != null }
		if (denied < 0) return null
		val next = calls.getOrNull(denied + 1) ?: return false
		val refused = calls[denied]
		if (next.tool == refused.tool && next.arguments == refused.arguments) return false
		return next.legal && (next.tool != "no_op" || refusalOf(refused.result)?.second == "WAIT")
	}
}
