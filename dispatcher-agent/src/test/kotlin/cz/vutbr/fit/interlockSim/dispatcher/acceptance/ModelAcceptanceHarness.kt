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

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaModelfileHashSource
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatExchange
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatTurn
import cz.vutbr.fit.interlockSim.dispatcher.trial.CorpusEntry
import cz.vutbr.fit.interlockSim.dispatcher.trial.ModelBackend
import cz.vutbr.fit.interlockSim.dispatcher.trial.OllamaForwarding
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialRecord
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialCorpus
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRun
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialRunner
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.http.HttpClient

/** The preflight of a profile failed (Issue #1631 item 1): no trial was run. */
class AcceptancePreflightFailedException(
	message: String
) : RuntimeException(message)

/** The tested tree: the commit and the sha256 of the jar the wired runs use (the result file records both). */
@Serializable
data class Provenance(
	val commit: String,
	val jarSha256: String
)

/**
 * The tested identity of a run (Issue #1631), pinned in `identity.json` at the first start: the provenance, the
 * identity of each profile of the run file, and the measured model of each profile after its first preflight.
 */
@Serializable
data class RunIdentity(
	val provenance: Provenance,
	val profiles: Map<String, ProfileIdentity>,
	val measured: Map<String, MeasuredIdentity> = emptyMap()
)

/**
 * The item 6/7 run of one cell as `perf.json` keeps it (Issue #1631): the facts of each answered cycle's calls, the
 * planned and reached cycles, and the failure that ended the run after model output, if any.
 */
@Serializable
data class PerfRun(
	val plannedCycles: Int,
	val reachedCycles: Int,
	/** The failure that ended the run ([V2TrialRun.start]), `null` when it ran to its end. */
	val failure: String? = null,
	/** An infrastructure failure after the model's first output (R50 keeps the run). */
	val failureAfterOutput: String? = null,
	val cycles: List<List<OllamaCallFacts>>
)

/**
 * A model for one attempt of a trial or a run: its [ModelBackend] and the infrastructure failures it saw, split at the
 * model's first output as [OllamaForwarding] splits them (R50).
 */
interface AttemptModel : ModelBackend {
	/** Whether the model has answered a `/api/chat` turn of the attempt. */
	val answered: Boolean

	/** The first transport error or HTTP failure before the model's first output, or `null`: the attempt is rerun. */
	val failureBeforeOutput: String?

	/** The first transport error or HTTP failure after the model's first output, or `null`: the attempt is kept. */
	val failureAfterOutput: String?

	/** Why the trial [record] is rerun (R50), or `null` when it is kept ([OllamaForwarding.rerunReasonOf]). */
	fun rerunReason(record: TrialRecord): String? = OllamaForwarding.rerunReasonOf(record, failureBeforeOutput, answered)
}

/**
 * The acceptance-test harness of #1631 (SP11.12): the code of the model acceptance test of #1445, run by Order 10 on
 * two models with no code change (the model comes from the profile ids of the run file). Its stages write everything
 * to [outRoot] (`build/acceptance/`), one folder per profile, and every stage resumes from what is there:
 *
 * 1. [preflight] (item 1) for every profile before the first trial; a failed line stops the run.
 * 2. [trials] for L1, L2 and L3 (items 2 to 4) in the cells of the run plan (a cell is profile × tool mode × station,
 *    Issue #1737), through the #1630 trial runner on the committed corpus of the cell's station (`shuntingLoopAI`,
 *    `cervenyUjezdAI`, the Praha low-traffic corpus), judged by [AcceptanceRules].
 * 3. [perf] (items 6 and 7): one lock-stepped run per cell, on its station, whose every cycle the model answers.
 * 4. [wired] (item 8): an `aiSweep` campaign grid per cell, on its station.
 * 5. [writeResults]: one result file per model (`result.json` and `result.md`).
 *
 * R50 is applied mechanically ([InfraCause]): only an infrastructure failure is rerun, a model answer never is, and a
 * set that needs more than [AcceptanceRules.MAX_RERUNS] reruns is void. The harness sets no sampling value: every
 * value comes from the cell's profile (`AcceptanceNoSamplingValueTest`).
 *
 * The creator closes the harness, which closes its HTTP client; each trial closes its own contexts (Issue #1807).
 */
class ModelAcceptanceHarness(
	private val run: AcceptanceRunFile,
	private val outRoot: File,
	private val endpoint: String,
	private val provenance: Provenance,
	private val wiredRunner: WiredRunner,
	private val commands: CommandRunner = ProcessCommandRunner,
	private val source: ModelfileHashSource = OllamaModelfileHashSource(endpoint),
	/** The model of each attempt; `null` forwards to the live Ollama at [endpoint] over the harness's one client. */
	model: ((DispatcherModelProfile) -> AttemptModel)? = null,
	/** Makes the harness's one HTTP client, at the first forwarded attempt. */
	clientFactory: () -> HttpClient = OllamaForwarding::newClient,
	private val track: (DefaultSimulationContext) -> DefaultSimulationContext = { it },
	/** The lock-step wait bound of a live cycle of a profile: its inference timeout plus the live margin. */
	private val waitBoundSeconds: (DispatcherModelProfile) -> Long = {
		it.inferenceTimeoutSeconds + LIVE_WAIT_MARGIN_SECONDS
	},
	private val profiles: DispatcherModelProfiles = DispatcherModelProfiles.shipped,
	private val log: (String) -> Unit = ::println
) : AutoCloseable {
	private val client = lazy(clientFactory)

	private val model: (DispatcherModelProfile) -> AttemptModel =
		model ?: {
			ForwardingAttempt(endpoint, it.inferenceTimeoutSeconds + LIVE_WAIT_MARGIN_SECONDS, client.value)
		}

	private val json =
		Json {
			prettyPrint = true
			encodeDefaults = true
		}

	init {
		run.check(profiles)
		pinRunFile()
		pinIdentity()
		val plan = RunPlan.of(run, profiles)
		outRoot.resolve(PLAN_FILE).writeText(json.encodeToString(RunPlan.serializer(), plan))
		log(plan.render())
	}

	override fun close() {
		if (client.isInitialized()) client.value.close()
	}

	/** Item 1 for every profile; writes `<profile>/preflight.json`. */
	fun preflight(): List<PreflightReport> {
		val runTags = run.profiles.mapNotNull { profiles.byId(it)?.derivedTag }.toSet()
		val reports =
			run.profiles.map { id ->
				val profile = effectiveProfile(id)
				MachineStatePreflight(endpoint, source, commands).check(profile, runTags).also {
					folderOf(id).resolve(PREFLIGHT_FILE).writeText(json.encodeToString(PreflightReport.serializer(), it))
				}
			}
		pinMeasured(reports.filter { it.passed })
		reports.firstOrNull { !it.passed }?.let { failed ->
			val line = failed.lines.first { !it.passed }
			throw AcceptancePreflightFailedException(
				"Acceptance preflight failed for '${failed.profile}' (${line.check}): ${line.output}; no trial was run"
			)
		}
		return reports
	}

	/** Items 2 to 4 ([item]) in the cells of the run plan. */
	fun trials(item: TrialItem) {
		requirePreflightPassed()
		val scope =
			when (item) {
				TrialItem.L1 -> run.items.l1
				TrialItem.L2 -> run.items.l2
				TrialItem.L3 -> run.items.l3
			}
		for (cell in run.cellsOf(scope)) {
			val network = TrialNetwork.of(cell.station)
			val cycles = cellCycles(cell, network)
			val hashes = cycles.mapValues { it.value.sha256 }
			val corpus = V2TrialCorpus.load(network)
			val sets =
				when (item) {
					// A tool with fewer target states than trials is not applicable on the station: no set runs.
					TrialItem.L1 -> {
						run.applicableTools(cell.station).map { tool ->
							tool to corpus.filter { it.targetTool == tool }.take(run.trialsPerTool)
						}
					}

					TrialItem.L2 -> {
						listOf(ALL_TOOLS to l2Entries(corpus, run.trialsPerTool))
					}

					TrialItem.L3 -> {
						listOf(ALL_TOOLS to spread(l3Eligible(corpus, cycles), run.l3Cycles))
					}
				}
			sets.forEach { (tool, entries) -> trialSet(cell, item, network, tool, entries, hashes) }
		}
	}

	private fun trialSet(
		cell: AcceptanceCell,
		item: TrialItem,
		network: TrialNetwork,
		tool: String,
		entries: List<CorpusEntry>,
		hashes: Map<Pair<Long, Long>, String>
	) {
		val ledger = TrialLedger(folderOf(cell.profile))
		val prefix = setPrefix(cell, item, network.example, tool)
		val profile = cell.profile(profiles)
		val runner =
			V2TrialRunner(
				waitBoundSeconds = waitBoundSeconds(profile),
				toolMode = cell.toolMode,
				track = track,
				profile = profile,
				network = network
			)
		entries.forEachIndexed { index, entry ->
			val id = "$prefix$index-s${entry.seed}-t${entry.step}"
			if (ledger.isDone(id)) return@forEachIndexed
			val expected = hashes[entry.seed to entry.step] ?: entry.messageSha256
			val seed = run.samplingSeeds[index % run.samplingSeeds.size]
			while (true) {
				if (ledger.reruns(prefix) > AcceptanceRules.MAX_RERUNS) {
					log("Acceptance: set $prefix is void (more than ${AcceptanceRules.MAX_RERUNS} reruns)")
					return
				}
				val attempt = model(profile)
				val record =
					try {
						runner.trial(entry, attempt, expected, injectDenial = item == TrialItem.L2, samplingSeed = seed)
					} catch (e: IllegalStateException) {
						ledger.append(InfraEvent(id, InfraCause.HARNESS_CRASH, e.message ?: e.toString()))
						continue
					}
				val reason = attempt.rerunReason(record)
				when {
					reason == null -> {
						ledger.append(TrialOutcome.of(id, cell.id, item, record, expected, attempt.failureAfterOutput))
						writeRequests(cell, item.name, record.exchanges)
						return@forEachIndexed
					}

					!record.messageMatches -> {
						val actual = record.stepMessage?.let(V2TrialCorpus::sha256)
						ledger.append(InfraEvent(id, InfraCause.MESSAGE_MISMATCH, "expected $expected, rebuilt $actual"))
						record.stepMessage?.let { folderOf(cell.profile).resolve("mismatch-${id.replace('/', '_')}.txt").writeText(it) }
					}

					attempt.failureBeforeOutput != null -> {
						ledger.append(InfraEvent(id, InfraCause.TRANSPORT, reason))
					}

					else -> {
						ledger.append(InfraEvent(id, InfraCause.HARNESS_CRASH, reason))
					}
				}
			}
		}
	}

	/**
	 * Items 6 and 7: one lock-stepped run on the cell's station per cell whose every cycle the model answers. R50 applies to
	 * the run as to a trial: a failure before any model output (transport, or the run's own failure) reruns it; a
	 * failure after output keeps the run, and `perf.json` records the failure and the planned and reached cycles.
	 */
	fun perf() {
		requirePreflightPassed()
		for (cell in run.cellsOf(run.items.perf)) {
			val file = cellFolder(cell).resolve(PERF_FILE)
			if (file.exists()) continue
			val ledger = TrialLedger(folderOf(cell.profile))
			val id = "${cell.id}/perf/"
			while (ledger.reruns(id) <= AcceptanceRules.MAX_RERUNS) {
				val attempt = model(cell.profile(profiles))
				val perfRun =
					try {
						perfRun(cell, attempt)
					} catch (e: IllegalStateException) {
						ledger.append(InfraEvent(id, InfraCause.HARNESS_CRASH, e.message ?: e.toString()))
						continue
					}
				val before = attempt.failureBeforeOutput
				when {
					before != null -> {
						ledger.append(InfraEvent(id, InfraCause.TRANSPORT, before))
					}

					perfRun.failure != null && !attempt.answered -> {
						ledger.append(InfraEvent(id, InfraCause.HARNESS_CRASH, "run failure before model output: ${perfRun.failure}"))
					}

					else -> {
						file.writeText(json.encodeToString(PerfRun.serializer(), perfRun))
						break
					}
				}
			}
		}
	}

	private fun perfRun(
		cell: AcceptanceCell,
		attempt: AttemptModel
	): PerfRun {
		val profile = cell.profile(profiles)
		val cycles = perfCyclesOf(run, cell)
		val trialRun =
			V2TrialRun(
				cycles * CONTROL_STEP_SECONDS * STEPS_PER_PERF_CYCLE + V2TrialRunner.TAIL_SECONDS,
				attempt,
				waitBoundSeconds(profile),
				cell.toolMode,
				track,
				profile = profile,
				network = TrialNetwork.of(cell.station),
				samplingSeed = run.samplingSeeds.first(),
				trafficSeed = run.trafficSeedsOf(cell.station).first()
			)
		val failure = trialRun.use { it.start() }
		writeRequests(cell, PERF_ITEM, trialRun.exchanges)
		val jsonPlan = cell.toolMode == ToolMode.JSON_PLAN
		val facts =
			cyclesOf(trialRun.exchanges)
				.take(cycles)
				.map { cycle -> cycle.map { OllamaCallFacts.of(it, ToolSurface.V2.toolNames, contentLeaks = !jsonPlan) } }
		return PerfRun(cycles, facts.size, failure?.toString(), attempt.failureAfterOutput, facts)
	}

	/**
	 * Item 8: the `aiSweep` grid of each cell the run plan names, with R50 applied to its runs. After each `aiSweep`
	 * invocation (its exit code is recorded), every run that aborted with no model output (the sweep's synthetic
	 * `CRASH` for a failed child preflight or launch) is an infrastructure failure: it is counted, its run JSON is moved
	 * aside and the grid runs again (`aiSweep` resumes the rest by run id). More than [AcceptanceRules.MAX_RERUNS]
	 * reruns void the cell's wired set.
	 */
	fun wired() {
		requirePreflightPassed()
		for (cell in run.cellsOf(run.items.wired)) {
			val grid = WiredRuns.gridOf(run, cell)
			val gridFile = cellFolder(cell).resolve(WIRED_GRID_FILE)
			WiredRuns.write(grid, gridFile)
			val ledger = TrialLedger(folderOf(cell.profile))
			val set = wiredSetOf(cell)
			val out = folderOf(cell.profile).resolve(WIRED_DIR)
			while (ledger.reruns(set) <= AcceptanceRules.MAX_RERUNS) {
				val exit = wiredRunner.run(gridFile, out)
				WiredRuns.recordExit(cellFolder(cell), exit)
				log("Acceptance: aiSweep of ${cell.id} exited with $exit")
				val crashed = WiredRuns.read(grid, out).filter { it.endCause == NO_OUTPUT_ABORT }
				if (crashed.isEmpty()) break
				crashed.forEach {
					ledger.append(InfraEvent("$set${it.runId}", InfraCause.HARNESS_CRASH, "aiSweep recorded $NO_OUTPUT_ABORT"))
					WiredRuns.moveAside(out, it.runId, folderOf(cell.profile).resolve(WIRED_ASIDE_DIR))
				}
			}
			if (ledger.reruns(set) > AcceptanceRules.MAX_RERUNS) {
				log("Acceptance: the wired set of ${cell.id} is void (more than ${AcceptanceRules.MAX_RERUNS} reruns)")
			}
		}
	}

	/** Writes one result file per model (`<profile>/result.json`, `<profile>/result.md`) from what the stages left. */
	fun writeResults(): List<AcceptanceResult> =
		run.profiles.map { id ->
			val result = AcceptanceResult.assemble(run, id, folderOf(id), provenance, profiles)
			folderOf(id).resolve(RESULT_JSON).writeText(json.encodeToString(AcceptanceResult.serializer(), result))
			folderOf(id).resolve(RESULT_MD).writeText(result.markdown())
			result
		}

	/** Every stage in order (the CI self-check runs the whole harness so). */
	fun runAll(): List<AcceptanceResult> {
		preflight()
		TrialItem.entries.forEach(::trials)
		perf()
		wired()
		return writeResults()
	}

	/**
	 * The message hash and the legal actions ([V2TrialCorpus.Cycle.legalActions]) of each corpus step for [cell] (the
	 * corpus is recorded with the default profile on V2; another profile's warning lead or token factor changes the
	 * text), rebuilt offline with no model and written before the cell's first trial (`<cell>/hashes-<example>.tsv`),
	 * then read back on resume.
	 */
	private fun cellCycles(
		cell: AcceptanceCell,
		network: TrialNetwork
	): Map<Pair<Long, Long>, CellCycle> {
		val file = cellFolder(cell).resolve("hashes-${network.example}.tsv")
		if (!file.exists()) {
			val profile = cell.profile(profiles).copy(toolMode = ToolMode.INLINED_TOOL_CALLS)
			val cycles = V2TrialCorpus.rebuildAll(network, profile, track)
			file.writeText(
				cycles.joinToString("\n") {
					"${it.seed}\t${it.tick}\t${V2TrialCorpus.sha256(it.canonicalMessage)}\t${it.legalActions}"
				}
			)
		}
		return file
			.readLines()
			.filter { it.isNotBlank() }
			.associate { line ->
				line.split('\t').let { (seed, tick, sha, legal) ->
					(seed.toLong() to tick.toLong()) to CellCycle(sha, legal.toInt())
				}
			}
	}

	/** A rebuilt corpus step of a cell: its message hash and its legal actions (capped at 3). */
	private class CellCycle(
		val sha256: String,
		val legalActions: Int
	)

	/**
	 * The L3 entries of [corpus]: its distinct cycles that offer at least [AcceptanceRules.L3_ACTIONS] legal actions
	 * (traffic-simulation-expert ruling, 2026-12-19), so several actions are possible in each.
	 */
	private fun l3Eligible(
		corpus: List<CorpusEntry>,
		cycles: Map<Pair<Long, Long>, CellCycle>
	): List<CorpusEntry> =
		corpus
			.distinctBy { it.seed to it.step }
			.filter { (cycles[it.seed to it.step]?.legalActions ?: 0) >= AcceptanceRules.L3_ACTIONS }
			.sortedWith(compareBy({ it.seed }, { it.step }))

	/** Copies the run file into [outRoot] at the first start; a resumed run with another file is refused. */
	private fun pinRunFile() {
		outRoot.mkdirs()
		val pinned = outRoot.resolve(RUN_FILE)
		val text = AcceptanceRunFile.json.encodeToString(AcceptanceRunFile.serializer(), run)
		if (pinned.exists()) {
			check(pinned.readText() == text) {
				"The run file differs from the one pinned at the first start ($pinned): the grid and the seed list are " +
					"not changed after an outcome is seen; use a new output folder"
			}
		} else {
			pinned.writeText(text)
		}
	}

	/**
	 * Pins the tested identity in `identity.json` at the first start: the provenance (commit, jar sha256) and the
	 * identity of every profile of the run file (#1587). A resumed run with another identity is refused, so completed
	 * trials are never labelled with an identity they did not run on.
	 */
	private fun pinIdentity() {
		val identity =
			RunIdentity(provenance, run.profiles.associateWith { ProfileIdentity.of(effectiveProfile(it)) })
		val file = outRoot.resolve(IDENTITY_FILE)
		if (!file.exists()) {
			file.writeText(json.encodeToString(RunIdentity.serializer(), identity))
			return
		}
		val pinned = json.decodeFromString(RunIdentity.serializer(), file.readText())
		check(pinned.copy(measured = emptyMap()) == identity) {
			"The tested identity differs from the one pinned at the first start ($file): pinned ${pinned.provenance} " +
				"${pinned.profiles}, now $provenance ${identity.profiles}; use a new -PacceptanceOut"
		}
	}

	/**
	 * Pins the measured identity of each passed preflight [reports] (Modelfile hash, `num_predict`, digest) at its
	 * first preflight; a later preflight that measures another one is refused.
	 */
	private fun pinMeasured(reports: List<PreflightReport>) {
		val file = outRoot.resolve(IDENTITY_FILE)
		val pinned = json.decodeFromString(RunIdentity.serializer(), file.readText())
		val measured = reports.mapNotNull { r -> r.measured?.let { r.profile to it } }.toMap()
		measured.forEach { (id, now) ->
			val before = pinned.measured[id] ?: return@forEach
			check(before == now) {
				"The measured model of '$id' differs from the one pinned at the first preflight ($file): pinned $before, " +
					"now $now; use a new -PacceptanceOut"
			}
		}
		file.writeText(json.encodeToString(RunIdentity.serializer(), pinned.copy(measured = measured + pinned.measured)))
	}

	/**
	 * Writes two `/api/chat` request bodies of [exchanges], the exchanges the model answered, for [item] in [cell], each
	 * once, as Ollama received them:
	 * - the first request (`<cell>/first-request-<item>.json`): the rendered request of item 5, with its message roles,
	 *   tool-result encoding and `format` schema;
	 * - the first request that follows a model reply in its cycle (`<cell>/later-request-<item>.json`, Issue #1828): it
	 *   shows whether the reply's reasoning is sent back, and in which field. The first of [exchanges] is never one: in
	 *   an L2 trial it follows the harness's injected call, not a reply of the model.
	 */
	private fun writeRequests(
		cell: AcceptanceCell,
		item: String,
		exchanges: List<ChatExchange>
	) {
		writeOnce(cell, firstRequestFile(item), exchanges.firstOrNull())
		writeOnce(cell, laterRequestFile(item), exchanges.drop(1).firstOrNull { it.turn.turnInCycle > 0 })
	}

	private fun writeOnce(
		cell: AcceptanceCell,
		name: String,
		exchange: ChatExchange?
	) {
		val file = cellFolder(cell).resolve(name)
		if (exchange != null && !file.exists()) file.writeText(exchange.turn.requestBody)
	}

	private fun requirePreflightPassed() {
		run.profiles.forEach { id ->
			val file = folderOf(id).resolve(PREFLIGHT_FILE)
			check(file.exists()) { "No preflight for '$id' in $file; run the preflight first" }
			val report = json.decodeFromString(PreflightReport.serializer(), file.readText())
			if (!report.passed) throw AcceptancePreflightFailedException("The preflight of '$id' failed; no trial runs")
		}
	}

	private fun folderOf(profile: String): File = outRoot.resolve(profile).apply { mkdirs() }

	private fun cellFolder(cell: AcceptanceCell): File =
		folderOf(cell.profile).resolve(cell.relativeFolder).apply {
			mkdirs()
		}

	/** [id]'s profile with the run file's recorded override (the prompt variant, `num_ctx`); the preflight and the identity read it. */
	private fun effectiveProfile(id: String): DispatcherModelProfile = run.effectiveProfileOf(id, profiles)

	/** One attempt on the live Ollama: [OllamaForwarding], the one forwarder of the trials, with its R50 split. */
	private class ForwardingAttempt(
		endpoint: String,
		responseTimeoutSeconds: Long,
		client: HttpClient
	) : AttemptModel {
		private val forwarding = OllamaForwarding(endpoint, responseTimeoutSeconds, client)
		override val answered: Boolean get() = forwarding.answered
		override val failureBeforeOutput: String? get() = forwarding.failureBeforeOutput
		override val failureAfterOutput: String? get() = forwarding.failureAfterOutput

		override fun chat(turn: ChatTurn): String = forwarding.chat(turn)

		override fun other(
			path: String,
			body: String
		): String = forwarding.other(path, body)
	}

	companion object {
		const val RUN_FILE: String = "run-file.json"
		const val PLAN_FILE: String = "run-plan.json"
		const val PREFLIGHT_FILE: String = "preflight.json"
		const val PERF_FILE: String = "perf.json"
		const val WIRED_GRID_FILE: String = "wired-grid.json"
		const val WIRED_DIR: String = "wired"
		const val WIRED_ASIDE_DIR: String = "wired-aside"
		const val IDENTITY_FILE: String = "identity.json"

		/** The item name of the item 6/7 run in a request file name. */
		const val PERF_ITEM: String = "perf"

		/** The file of [item]'s first `/api/chat` request body in a cell folder. */
		fun firstRequestFile(item: String): String = "first-request-$item.json"

		/** The file of [item]'s first `/api/chat` request body after a model reply in a cell folder (Issue #1828). */
		fun laterRequestFile(item: String): String = "later-request-$item.json"

		/** The end cause `aiSweep` records for a run with no model output (a failed child preflight or launch). */
		const val NO_OUTPUT_ABORT: String = "CRASH"

		/** The infrastructure-event prefix of [cell]'s wired set. */
		fun wiredSetOf(cell: AcceptanceCell): String = "${cell.id}/wired/"

		const val RESULT_JSON: String = "result.json"
		const val RESULT_MD: String = "result.md"

		/** The set name of the L2 and L3 sets, which mix the tools' target messages. */
		const val ALL_TOOLS: String = "all"

		/** The L2 set's target messages: the route tools, whose cycles offer a correction after the denial. */
		val ROUTE_TOOLS: Set<String> = setOf("set_route", "approve_train")

		/** The lock-step's margin over the profile's inference timeout for a live cycle. */
		const val LIVE_WAIT_MARGIN_SECONDS: Long = 120L
		private const val CONTROL_STEP_SECONDS = 2L

		/**
		 * The control steps the item 6/7 run gives each cycle: since Issue #1833 a cycle that handed commands over is
		 * followed by one step with no cycle, so a run of one step per cycle ends short of its cycles. Only the first
		 * [perfCyclesOf] cycles are read.
		 */
		private const val STEPS_PER_PERF_CYCLE = 2L

		/**
		 * The cycles of [exchanges], in order: a cycle starts at each exchange with `turnInCycle == 0` (not at each tick:
		 * a cycle that ends without success is followed by another at the same tick).
		 */
		fun cyclesOf(exchanges: List<ChatExchange>): List<List<ChatExchange>> =
			buildList<MutableList<ChatExchange>> {
				exchanges.forEach { if (it.turn.turnInCycle == 0 || isEmpty()) add(mutableListOf(it)) else last() += it }
			}

		/**
		 * The cycles of the item 6/7 run of [cell]: the run file's count, and in the JSON-plan mode (one call per cycle)
		 * at least [AcceptanceRules.MIN_RUNAWAY_CALLS], so item 7 has its calls.
		 */
		fun perfCyclesOf(
			run: AcceptanceRunFile,
			cell: AcceptanceCell
		): Int =
			if (cell.toolMode ==
				ToolMode.JSON_PLAN
			) {
				maxOf(run.perfCycles, AcceptanceRules.MIN_RUNAWAY_CALLS)
			} else {
				run.perfCycles
			}

		/** The trial-id prefix of one set. */
		fun setPrefix(
			cell: AcceptanceCell,
			item: TrialItem,
			corpus: String,
			tool: String
		): String = "${cell.id}/$item/$corpus/$tool/"

		/** The [n] L2 entries of [corpus]: its target messages of the [ROUTE_TOOLS], evenly spread. */
		fun l2Entries(
			corpus: List<CorpusEntry>,
			n: Int
		): List<CorpusEntry> = spread(corpus.filter { it.targetTool in ROUTE_TOOLS }, n)

		/** [n] entries evenly spread over [entries]. */
		fun spread(
			entries: List<CorpusEntry>,
			n: Int
		): List<CorpusEntry> {
			val k = minOf(n, entries.size)
			return (0 until k).map { entries[it * entries.size / k] }
		}
	}
}
