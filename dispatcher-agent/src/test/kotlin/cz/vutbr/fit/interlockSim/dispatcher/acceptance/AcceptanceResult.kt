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

import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import cz.vutbr.fit.interlockSim.dispatcher.trial.V2TrialCorpus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** The transport figures of one cell (Issue #1631 item 5): what the mode sent and what it gave. */
@Serializable
data class TransportLine(
	val cell: String,
	val calls: Int,
	/** The rendered request of the cell's first call: its length, `think`, and whether it carried `format`. */
	val firstRequestChars: Int? = null,
	val think: Boolean? = null,
	val format: Boolean = false,
	val promptEvalCountP50: Int? = null,
	val promptEvalCountMax: Int? = null,
	/** L1 over all tools and corpora, k/n. */
	val legalCallRate: String,
	/** L2 over all corpora, k/n. */
	val correctedAfterDenialRate: String,
	val thinkingCharsP50: Int? = null,
	val contentCharsP50: Int? = null,
	val cycleWallP50Ms: Double? = null,
	/** On a JSON-plan cell: whether Ollama kept `think` with `format` (#1632); `null` on other cells. */
	val thinkKeptWithFormat: String? = null,
	/**
	 * The files that hold the first `/api/chat` request body of each item in the cell (`<profile>/<mode>/first-request-
	 * <item>.json`): the whole rendered request, message roles, tool-result encoding and `format` schema included.
	 */
	val firstRequestFiles: List<String> = emptyList(),
	/**
	 * The files that hold each item's first `/api/chat` request body that follows a model reply in the cell
	 * (`<profile>/<mode>/later-request-<item>.json`, Issue #1828): whether and in which field the reply's reasoning is
	 * sent back. A JSON-plan cycle has one request, so such a cell has none.
	 */
	val laterRequestFiles: List<String> = emptyList()
)

/** The identity of the profile the result is for (#1587). */
@Serializable
data class ProfileIdentity(
	val id: String,
	val tag: String,
	val derivedTag: String,
	val expectedModelfileSha256: String? = null,
	val expectedNumPredict: Int? = null,
	val think: Boolean? = null,
	val numCtx: Long,
	val temperature: Float,
	val provisional: Boolean,
	/** The prompt variant the trials ran (Issue #1804); `null` only in a result written before this field. */
	val promptVariant: PromptVariant? = null,
	/** The profile keys the run file overrides (`promptVariant`, `numCtx`; Issue #1737), empty for the shipped values. */
	val profileOverrides: List<String> = emptyList()
) {
	companion object {
		/** The identity of [profile]. */
		fun of(profile: DispatcherModelProfile): ProfileIdentity =
			ProfileIdentity(
				profile.id,
				profile.tag,
				profile.derivedTag,
				profile.expectedModelfileSha256,
				profile.expectedNumPredict,
				profile.think,
				profile.numCtx,
				profile.temperature,
				profile.provisional,
				profile.promptVariant,
				profile.overrides
			)
	}
}

/** A set that needed more than [AcceptanceRules.MAX_RERUNS] infrastructure reruns (R50). */
@Serializable
data class VoidSet(
	val set: String,
	val reruns: Int,
	val causes: List<String>
)

/**
 * The result file of one model (Issue #1631): every pass line of items 1 to 8 per cell and per corpus, the recorded
 * figures, the preflight lines with their commands, the run plan, the seed list, the void sets, the commit, the jar
 * sha256 and the profile identity of #1587. How the cells combine into a verdict on the model is decided at the
 * Order 10 replan; this file reports every cell.
 */
@Serializable
data class AcceptanceResult(
	val profile: ProfileIdentity,
	val provenance: Provenance,
	val corpusSha256: Map<String, String>,
	val runFile: AcceptanceRunFile,
	val plan: RunPlan? = null,
	val preflight: PreflightReport? = null,
	val passLines: List<PassLine>,
	val transport: List<TransportLine>,
	val perf: Map<String, PerfFigures>,
	val wired: Map<String, List<AcceptanceRules.WiredRun>>,
	/** The exit code of each `aiSweep` invocation of a cell's wired grid, in order (a rerun adds one). */
	val wiredExits: Map<String, List<Int>> = emptyMap(),
	val voidSets: List<VoidSet>
) {
	/** The result as the Markdown table Order 10 posts. */
	fun markdown(): String =
		buildString {
			appendLine("# Model acceptance result: `${profile.id}` (Issue #1631)")
			appendLine()
			appendLine(
				"Model `${profile.derivedTag}`; prompt variant `${profile.promptVariant ?: "unknown"}`; " +
					"commit `${provenance.commit}`; jar sha256 `${provenance.jarSha256}`; " +
					"num_ctx ${profile.numCtx}; think ${profile.think ?: "unset"}; num_predict " +
					"${profile.expectedNumPredict ?: "unset"}; Modelfile ${profile.expectedModelfileSha256 ?: "not pinned"}."
			)
			appendLine(
				"A later push to a row at or below the tested commit voids this result, unless it changes only tests or docs."
			)
			appendLine()
			plan?.let {
				appendLine(
					"Planned: ${it.plannedCycles} cycles, at most ${it.plannedCalls} calls; " +
						"estimated wall ${it.estimatedWallSeconds?.let { s -> "$s s" } ?: "unknown"}; ${it.wiredRuns} wired runs."
				)
			}
			appendLine("Seeds: sampling ${runFile.samplingSeeds}, traffic ${runFile.trafficSeeds}.")
			appendLine("Corpora: ${corpusSha256.entries.joinToString { "`${it.key}` sha256 `${it.value}`" }}.")
			appendLine()
			appendLine("## Preflight (item 1)")
			appendLine()
			appendLine("| Check | Command | Output | Pass |")
			appendLine("|---|---|---|---|")
			preflight?.lines?.forEach {
				appendLine(
					"| ${it.check} | `${cell(it.command)}` | ${cell(it.output)} | ${it.passed} |"
				)
			}
			preflight?.let {
				appendLine()
				appendLine(
					"Load time ${it.loadMs?.let { ms ->
						"%.0f ms".format(ms)
					} ?: "-"}; VRAM ${it.vram ?: "-"}."
				)
			}
			appendLine()
			appendLine("## Pass lines")
			appendLine()
			appendLine("| Item | Cell | Corpus | Tool | Verdict | Figure | Rule |")
			appendLine("|---|---|---|---|---|---|---|")
			passLines.forEach {
				appendLine(
					"| ${it.item} | ${it.cell} | ${it.corpus ?: "-"} | ${it.tool ?: "-"} | ${it.verdict} | ${cell(it.figure)} | " +
						"${cell(it.rule)} |"
				)
			}
			appendLine()
			appendLine("## Transport (item 5)")
			appendLine()
			appendLine(
				"| Cell | Calls | Request chars | think | format | prompt_eval p50/max | Legal | Corrected | " +
					"Thinking/content chars p50 | Cycle wall p50 ms | think kept with format | First and later requests |"
			)
			appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|")
			transport.forEach {
				appendLine(
					"| ${it.cell} | ${it.calls} | ${it.firstRequestChars ?: "-"} | ${it.think ?: "-"} | ${it.format} | " +
						"${it.promptEvalCountP50 ?: "-"}/${it.promptEvalCountMax ?: "-"} | ${it.legalCallRate} | " +
						"${it.correctedAfterDenialRate} | ${it.thinkingCharsP50 ?: "-"}/${it.contentCharsP50 ?: "-"} | " +
						"${it.cycleWallP50Ms?.let { ms -> "%.0f".format(ms) } ?: "-"} | ${it.thinkKeptWithFormat ?: "-"} | " +
						"${(it.firstRequestFiles + it.laterRequestFiles).joinToString(" ") { f -> "`$f`" }.ifEmpty { "-" }} |"
				)
			}
			appendLine()
			appendLine("## Recorded figures (item 7)")
			appendLine()
			appendLine("Thinking and content are reported as eval_count plus the character lengths of both parts; no token")
			appendLine("split is estimated (rule of #1635).")
			appendLine()
			perf.forEach { (cellId, f) -> appendLine("- $cellId: $f") }
			appendLine()
			if (wiredExits.isNotEmpty()) {
				appendLine("## Wired runs (item 8)")
				appendLine()
				wiredExits.forEach { (cellId, exits) -> appendLine("- $cellId: aiSweep exit codes $exits; runs ${wired[cellId]}") }
				appendLine()
			}
			appendLine("## Void sets")
			appendLine()
			if (voidSets.isEmpty()) {
				appendLine("None.")
			} else {
				voidSets.forEach {
					appendLine("- ${it.set}: ${it.reruns} reruns (${it.causes})")
				}
			}
		}

	companion object {
		private val json = Json { ignoreUnknownKeys = true }

		private fun cell(text: String): String = text.replace("|", "\\|").replace("\n", " ")

		/** The result of [profileId] from what the harness stages left in [folder]. */
		fun assemble(
			run: AcceptanceRunFile,
			profileId: String,
			folder: File,
			provenance: Provenance,
			profiles: DispatcherModelProfiles
		): AcceptanceResult {
			val ledger = TrialLedger(folder)
			val outcomes = ledger.outcomes()
			val infra = ledger.infra()
			val cells = run.cells.filter { it.profile == profileId }
			val profile = run.effectiveProfileOf(profileId, profiles)
			val voidSets = voidSetsOf(infra)
			val voidPrefixes = voidSets.map { it.set }.toSet()
			val preflight =
				folder.resolve(ModelAcceptanceHarness.PREFLIGHT_FILE).takeIf { it.exists() }?.let {
					json.decodeFromString(PreflightReport.serializer(), it.readText())
				}
			val lines = mutableListOf<PassLine>()
			preflight?.lines?.forEach {
				lines +=
					PassLine(
						"1",
						profileId,
						verdict = if (it.passed) Verdict.PASS else Verdict.FAIL,
						figure = it.output,
						rule = it.check
					)
			}
			val perf = mutableMapOf<String, PerfFigures>()
			val wired = mutableMapOf<String, List<AcceptanceRules.WiredRun>>()
			val wiredExits = mutableMapOf<String, List<Int>>()
			for (cell in cells) {
				lines += trialLines(run, cell, outcomes, voidPrefixes)
				val perfRun = perfOf(folder, cell)
				val perfCycles = perfRun?.cycles.orEmpty()
				val cellCalls = outcomes.filter { it.cell == cell.id }.flatMap { it.facts } + perfCycles.flatten()
				val numCtx = cell.profile(profiles).numCtx
				if (cell in run.cellsOf(run.items.perf) || cellCalls.isNotEmpty()) {
					lines +=
						AcceptanceRules.contextFits(
							cell.id,
							cellCalls,
							numCtx,
							perfRun,
							runSelected = cell in run.cellsOf(run.items.perf)
						)
				}
				if (cell in run.cellsOf(run.items.perf)) {
					val figures = AcceptanceRules.perfFigures(perfCycles)
					perf[cell.id] = figures
					lines +=
						if ("${cell.id}/perf/" in voidPrefixes) {
							PassLine("7", cell.id, verdict = Verdict.VOID, figure = "void", rule = "R50")
						} else {
							AcceptanceRules.perf(cell.id, figures, profile.expectedNumPredict, perfRun)
						}
				}
				if (cell in run.cellsOf(run.items.wired)) {
					val runs = WiredRuns.read(WiredRuns.gridOf(run, cell), folder.resolve(ModelAcceptanceHarness.WIRED_DIR))
					wired[cell.id] = runs
					wiredExits[cell.id] = WiredRuns.exitsOf(folder.resolve(cell.relativeFolder))
					lines +=
						if (ModelAcceptanceHarness.wiredSetOf(cell) in voidPrefixes) {
							PassLine("8", cell.id, verdict = Verdict.VOID, figure = "void", rule = "R50")
						} else {
							AcceptanceRules.wired(cell.id, runs)
						}
				}
			}
			val plan =
				folder.parentFile.resolve(ModelAcceptanceHarness.PLAN_FILE).takeIf { it.exists() }?.let {
					json.decodeFromString(RunPlan.serializer(), it.readText())
				}
			return AcceptanceResult(
				profile = ProfileIdentity.of(profile),
				provenance = provenance,
				corpusSha256 =
					run.stations
						.getValue(profileId)
						.associateWith { example ->
							V2TrialCorpus.sha256(
								checkNotNull(
									V2TrialCorpus::class.java.getResource(V2TrialCorpus.resourceOf(TrialNetwork.of(example)))
								).readText()
							)
						},
				runFile = run,
				plan = plan,
				preflight = preflight,
				passLines = lines,
				transport =
					cells.map {
						transportOf(it, outcomes, perfOf(folder, it)?.cycles.orEmpty(), cells)
							.copy(
								firstRequestFiles = requestFilesOf(folder, it, ModelAcceptanceHarness::firstRequestFile),
								laterRequestFiles = requestFilesOf(folder, it, ModelAcceptanceHarness::laterRequestFile)
							)
					},
				perf = perf,
				wired = wired,
				wiredExits = wiredExits,
				voidSets = voidSets
			)
		}

		private fun trialLines(
			run: AcceptanceRunFile,
			cell: AcceptanceCell,
			outcomes: List<TrialOutcome>,
			voidPrefixes: Set<String>
		): List<PassLine> =
			buildList {
				val example = cell.station

				fun set(
					item: TrialItem,
					tool: String
				): Pair<List<TrialOutcome>, Boolean> {
					val prefix = ModelAcceptanceHarness.setPrefix(cell, item, example, tool)
					return outcomes.filter { it.id.startsWith(prefix) } to (prefix in voidPrefixes)
				}
				if (cell in run.cellsOf(run.items.l1)) {
					val counts = V2TrialCorpus.countsOf(TrialNetwork.of(example))
					run.tools.forEach { tool ->
						val (s, void) = set(TrialItem.L1, tool)
						add(AcceptanceRules.l1(cell.id, example, tool, s, void, run.trialsPerTool, counts[tool] ?: 0))
					}
				}
				if (cell in run.cellsOf(run.items.l2)) {
					val (s, void) = set(TrialItem.L2, ModelAcceptanceHarness.ALL_TOOLS)
					add(AcceptanceRules.l2(cell.id, example, s, void, run.trialsPerTool))
				}
				if (cell in run.cellsOf(run.items.l3)) {
					val (s, void) = set(TrialItem.L3, ModelAcceptanceHarness.ALL_TOOLS)
					val l1Trials = outcomes.filter { it.cell == cell.id && it.item == TrialItem.L1 }
					add(AcceptanceRules.l3(cell.id, example, s, void, run.l3Cycles, l1Trials))
				}
			}

		/** The sets with more than [AcceptanceRules.MAX_RERUNS] infrastructure failures, by set prefix. */
		private fun voidSetsOf(infra: List<InfraEvent>): List<VoidSet> =
			infra
				.groupBy { setOfId(it.id) }
				.filterValues { it.size > AcceptanceRules.MAX_RERUNS }
				.map { (set, events) -> VoidSet(set, events.size, events.map { "${it.cause}: ${it.detail}" }) }

		/** The set prefix of a trial id (`<profile>/<mode>/<item>/<corpus>/<tool>/`) or of the perf run. */
		private fun setOfId(id: String): String = if (id.endsWith("/perf/")) id else id.substring(0, id.lastIndexOf('/') + 1)

		private fun perfOf(
			folder: File,
			cell: AcceptanceCell
		): PerfRun? =
			folder
				.resolve(cell.relativeFolder)
				.resolve(ModelAcceptanceHarness.PERF_FILE)
				.takeIf { it.exists() }
				?.let { json.decodeFromString(PerfRun.serializer(), it.readText()) }

		/** The request files of [cell] under [folder] that [nameOf] names per item, as paths relative to [folder]. */
		private fun requestFilesOf(
			folder: File,
			cell: AcceptanceCell,
			nameOf: (String) -> String
		): List<String> =
			(listOf(TrialItem.L1.name, TrialItem.L2.name, TrialItem.L3.name, ModelAcceptanceHarness.PERF_ITEM))
				.map { "${cell.relativeFolder}/${nameOf(it)}" }
				.filter { folder.resolve(it).exists() }

		private fun transportOf(
			cell: AcceptanceCell,
			outcomes: List<TrialOutcome>,
			perf: List<List<OllamaCallFacts>>,
			cells: List<AcceptanceCell>
		): TransportLine {
			val mine = outcomes.filter { it.cell == cell.id }
			val calls = mine.flatMap { it.facts } + perf.flatten()
			val figures = AcceptanceRules.perfFigures(mine.map { it.facts } + perf)
			val l1 = mine.filter { it.item == TrialItem.L1 }
			val l2 = mine.filter { it.item == TrialItem.L2 }
			val first = calls.firstOrNull()
			val firstJsonPlan = cells.firstOrNull { it.toolMode == ToolMode.JSON_PLAN }
			val thinkKept =
				if (cell == firstJsonPlan) {
					val asked = calls.filter { it.think == true && it.format }
					when {
						asked.isEmpty() -> "not asked (no request sets think)"
						asked.any { it.thinkingChars > 0 } -> "kept (${asked.count { it.thinkingChars > 0 }}/${asked.size} replies think)"
						else -> "not kept (0/${asked.size} replies think)"
					}
				} else {
					null
				}
			return TransportLine(
				cell = cell.id,
				calls = calls.size,
				firstRequestChars = first?.requestChars,
				think = first?.think,
				format = first?.format ?: false,
				promptEvalCountP50 = figures.promptEvalCountP50,
				promptEvalCountMax = figures.promptEvalCountMax,
				legalCallRate = "${l1.count { it.anyLegal }}/${l1.size}",
				correctedAfterDenialRate = "${l2.count { it.denialAnswer.corrected }}/${l2.size}",
				thinkingCharsP50 = figures.thinkingCharsP50,
				contentCharsP50 = figures.contentCharsP50,
				cycleWallP50Ms = figures.cycleWallP50Ms,
				thinkKeptWithFormat = thinkKept
			)
		}
	}
}
