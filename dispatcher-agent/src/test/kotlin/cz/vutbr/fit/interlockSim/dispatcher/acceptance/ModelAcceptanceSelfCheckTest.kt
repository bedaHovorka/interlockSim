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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfile
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.dispatcher.sweep.SweepGrid
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.trial.ChatTurn
import cz.vutbr.fit.interlockSim.dispatcher.trial.CorpusScript
import cz.vutbr.fit.interlockSim.dispatcher.trial.OllamaForwarding
import cz.vutbr.fit.interlockSim.dispatcher.trial.ReleaseSpy
import cz.vutbr.fit.interlockSim.dispatcher.trial.TrialNetwork
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.http.HttpClient

/**
 * The CI self-check of the acceptance harness (Issue #1631): the whole harness runs against scripted models and a
 * MockWebServer Ollama, so CI proves the judge without Ollama. One run passes every item, one fails every item, a
 * transport-failing model voids its sets, a failed machine-state check stops the run before the first trial, and a
 * restarted run resumes by trial id.
 */
@DisplayName("#1631 — the acceptance harness judges scripted models without Ollama")
class ModelAcceptanceSelfCheckTest : DispatcherKoinTestBase() {
	@TempDir
	lateinit var out: File

	private val spy = ReleaseSpy()
	private val ollama: MockWebServer = ScriptedAcceptance.ollama()
	private val endpoint: String = ollama.url("/").toString().trimEnd('/')

	@AfterEach
	fun stopOllama() = ollama.shutdown()

	private fun runFile(
		toolModes: List<ToolMode> = listOf(ToolMode.INLINED_TOOL_CALLS, ToolMode.JSON_PLAN),
		stations: List<String> = listOf(TrialNetwork.CERVENY_UJEZD.example),
		items: ItemPlan = ItemPlan(CellScope.ALL, CellScope.ALL, CellScope.ALL, CellScope.ALL, CellScope.ALL)
	) = AcceptanceRunFile(
		profiles = listOf(PROFILE),
		toolModes = toolModes,
		baseToolMode = ToolMode.INLINED_TOOL_CALLS,
		stations = mapOf(PROFILE to stations),
		// ThinkingCap leaves 92 tokens at its shipped num_ctx; the run file gives it the reserve (Issue #1737).
		overrides = mapOf(PROFILE to ProfileOverride(numCtx = RESERVE_NUM_CTX)),
		tools = listOf("set_route", "approve_train"),
		items = items,
		trialsPerTool = 1,
		l3Cycles = 1,
		samplingSeeds = listOf(SAMPLING_SEED)
	)

	private fun harness(
		run: AcceptanceRunFile,
		model: (DispatcherModelProfile) -> AttemptModel,
		commands: CommandRunner = ScriptedAcceptance.Commands(),
		sweep: WiredRunner = ScriptedAcceptance.Sweep(),
		waitBoundSeconds: Long = WAIT_BOUND_SECONDS,
		provenance: Provenance = Provenance("commit-under-test", "jar-sha256-under-test"),
		outRoot: File = out
	) = ModelAcceptanceHarness(
		run = run,
		outRoot = outRoot,
		endpoint = endpoint,
		provenance = provenance,
		wiredRunner = sweep,
		commands = commands,
		model = model,
		track = spy,
		waitBoundSeconds = { waitBoundSeconds }
	)

	/** A finished whole run of the harness on the good model, and what its cases read of it. */
	private class SharedRun(
		val out: File,
		val results: List<AcceptanceResult>,
		val grids: List<SweepGrid>,
		val trackedContexts: Int
	) {
		fun profileFile(path: String): File = out.resolve(PROFILE).resolve(path)
	}

	/**
	 * The whole run [name], made by the first case that asks for it and read by the others: a whole run takes tens
	 * of seconds, and these cases differ only in what they assert (Issue #1821). A run that throws or leaves a
	 * context open is not kept, so every case that reads it fails, each with the cause.
	 */
	private fun sharedRun(
		name: String,
		run: AcceptanceRunFile,
		commands: CommandRunner = ScriptedAcceptance.Commands()
	): SharedRun =
		sharedRuns.getOrPut(name) {
			val folder = sharedOut.resolve(name)
			val grids = mutableListOf<SweepGrid>()
			val sweep =
				WiredRunner { gridFile, out ->
					grids += SweepGrid.load(gridFile.toPath())
					ScriptedAcceptance.Sweep().run(gridFile, out)
				}
			val good = ScriptedAcceptance.GoodModel()
			val results = harness(run, { good }, commands, sweep, outRoot = folder).runAll()
			// Issue #1807: every context of every stage was closed by its creator before the next one opened. Checked
			// here, not in a case: the teardown of the first case closes every scope, so a later check cannot fail.
			spy.assertReleased()
			SharedRun(folder, results, grids, trackedContextCount)
		}

	private fun goodRun(): SharedRun = sharedRun("good", runFile())

	private fun threeStationsRun(): SharedRun =
		sharedRun("three-stations", threeStationRun(), ScriptedAcceptance.Commands(withQwen = true))

	/** The preflight of a run against an Ollama that answers the prewarm with [generateReply]. */
	private fun preflightAgainst(generateReply: String): List<PreflightReport> {
		val other = ScriptedAcceptance.ollama(generateReply = generateReply)
		return try {
			ModelAcceptanceHarness(
				run = runFile(),
				outRoot = out,
				endpoint = other.url("/").toString().trimEnd('/'),
				provenance = Provenance("commit-under-test", "jar-sha256-under-test"),
				wiredRunner = ScriptedAcceptance.Sweep(),
				commands = ScriptedAcceptance.Commands(),
				model = { ScriptedAcceptance.GoodModel() },
				track = { it.tracked() }
			).preflight()
		} finally {
			other.shutdown()
		}
	}

	private fun verdicts(result: AcceptanceResult): Map<String, Set<Verdict>> =
		result.passLines.groupBy { it.item }.mapValues { (_, lines) -> lines.map { it.verdict }.toSet() }

	@Test
	fun `a good model passes every item in both tool modes and the result file holds every line`() {
		val shared = goodRun()
		val result = shared.results.single()

		assertThat(shared.trackedContexts, name = "contexts the test base tracks").isEqualTo(0)
		assertThat(verdicts(result)).isEqualTo(
			listOf("1", "L1", "L2", "L3", "6", "7", "8").associateWith {
				setOf(Verdict.PASS)
			}
		)
		assertThat(
			result.passLines
				.filter { it.item == "L1" }
				.map { it.cell to it.tool }
				.toSet()
		).isEqualTo(
			setOf(
				"$PROFILE/INLINED_TOOL_CALLS/${TrialNetwork.CERVENY_UJEZD.example}",
				"$PROFILE/JSON_PLAN/${TrialNetwork.CERVENY_UJEZD.example}"
			).flatMap { c ->
				listOf(
					c to "set_route",
					c to "approve_train"
				)
			}.toSet()
		)
		assertThat(result.provenance.jarSha256).isEqualTo("jar-sha256-under-test")
		assertThat(result.profile.id).isEqualTo(PROFILE)
		assertThat(result.voidSets).isEmpty()
		assertThat(result.runFile.samplingSeeds).isEqualTo(listOf(SAMPLING_SEED))
		assertThat(
			result.transport
				.single { it.cell == "$PROFILE/JSON_PLAN/${TrialNetwork.CERVENY_UJEZD.example}" }
				.thinkKeptWithFormat
				.orEmpty()
		).contains("kept")
		val md =
			shared
				.profileFile(ModelAcceptanceHarness.RESULT_MD)
				.readText()
		assertThat(md).contains("ollama ps")
		assertThat(md).contains("; prompt variant `V2`; ")
		val realCalls = result.copy(profile = result.profile.copy(promptVariant = PromptVariant.V2_REAL_CALLS))
		assertThat(realCalls.markdown()).contains("; prompt variant `V2_REAL_CALLS`; ")
		assertThat(md).contains("nvidia-smi")
		assertThat(
			shared
				.profileFile(ModelAcceptanceHarness.RESULT_JSON)
				.exists()
		).isTrue()
	}

	@Test
	fun `the harness sets no sampling value of its own - every request carries the profile's temperature and seed`() {
		val good = ScriptedAcceptance.GoodModel()
		val run = runFile(items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE))

		harness(run, { good }).apply {
			preflight()
			trials(TrialItem.L1)
		}

		assertThat(good.requests).isNotEmpty()
		good.requests.forEach { body ->
			val options =
				Json
					.parseToJsonElement(body)
					.jsonObject["options"]
					?.jsonObject
					.orEmpty()
			assertThat(options["temperature"]?.jsonPrimitive?.content, name = "temperature").isEqualTo("1.0")
			assertThat(options.keys, name = "sampling keys").doesNotContain("top_p")
			assertThat(options.keys, name = "sampling keys").doesNotContain("top_k")
			if ("\"format\"" in body) {
				assertThat(options["seed"]?.jsonPrimitive?.content, name = "JSON-plan seed").isEqualTo(SAMPLING_SEED.toString())
			}
		}
	}

	@Test
	fun `every forwarded trial of a harness goes over its one HTTP client, which close() ends`() {
		val live = ScriptedAcceptance.ollama(chatReply = CorpusScript.DONE_REPLY)
		try {
			val clients = mutableListOf<HttpClient>()
			val run = runFile(items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.NONE, CellScope.ALL, CellScope.NONE))
			ModelAcceptanceHarness(
				run = run,
				outRoot = out,
				endpoint = live.url("/").toString().trimEnd('/'),
				provenance = Provenance("commit-under-test", "jar-sha256-under-test"),
				wiredRunner = ScriptedAcceptance.Sweep(),
				commands = ScriptedAcceptance.Commands(),
				clientFactory = { OllamaForwarding.newClient().also { clients += it } },
				track = spy,
				waitBoundSeconds = { WAIT_BOUND_SECONDS }
			).use {
				it.preflight()
				it.trials(TrialItem.L1)
				it.perf()
			}

			assertThat(TrialLedger(out.resolve(PROFILE)).outcomes().size, name = "trials run").isGreaterThan(1)
			assertThat(clients, name = "clients made").hasSize(1)
			assertThat(clients.single().isTerminated, name = "the client is closed").isTrue()
			spy.assertReleased()
		} finally {
			live.shutdown()
		}
	}

	@Test
	fun `a trial that runs out of memory ends the harness with no rerun and no kept trial`() {
		val outOfMemory =
			object : ScriptedAcceptance.ScriptedModel() {
				override fun answer(turn: ChatTurn): String = throw OutOfMemoryError("Java heap space")
			}
		val run = runFile(items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE))
		val harness = harness(run, { outOfMemory })
		harness.preflight()

		assertFailure { harness.trials(TrialItem.L1) }.isInstanceOf<OutOfMemoryError>().messageContains("tick ")
		assertThat(TrialLedger(out.resolve(PROFILE)).outcomes(), name = "kept trials").isEmpty()
		assertThat(TrialLedger(out.resolve(PROFILE)).infra(), name = "reruns").isEmpty()
		spy.assertReleased()
	}

	@Test
	fun `a bad model fails every trial item and items 6 to 8`() {
		val result =
			harness(runFile(), {
				ScriptedAcceptance.BadModel()
			}, sweep = ScriptedAcceptance.Sweep(2, null)).runAll().single()

		val v = verdicts(result)
		assertThat(v.getValue("1")).isEqualTo(setOf(Verdict.PASS))
		listOf("L1", "L2", "L3", "6", "7", "8").forEach {
			assertThat(v.getValue(it), name = "item $it").isEqualTo(setOf(Verdict.FAIL))
		}
		val leaked = result.passLines.filter { it.item == "L1" && it.cell.contains("INLINED_TOOL_CALLS") }
		assertThat(leaked.all { ", 0 leaked" !in it.figure }, name = "leaks counted: $leaked").isTrue()
	}

	@Test
	fun `a JSON plan of three no_op actions with an object reason fails L1 and L3 - the production parser refuses it`() {
		val run =
			runFile(
				toolModes = listOf(ToolMode.JSON_PLAN),
				items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.ALL, CellScope.NONE, CellScope.NONE)
			).copy(baseToolMode = ToolMode.JSON_PLAN)

		val result = harness(run, { ScriptedAcceptance.ObjectReasonPlanModel() }).runAll().single()

		val v = verdicts(result)
		assertThat(v.getValue("L1"), name = "L1").isEqualTo(setOf(Verdict.FAIL))
		assertThat(v.getValue("L3"), name = "L3").isEqualTo(setOf(Verdict.FAIL))
		val outcomes = TrialLedger(out.resolve(PROFILE)).outcomes()
		assertThat(outcomes.map { it.answerParsed }.toSet(), name = "answer parsed").isEqualTo(setOf(false))
		assertThat(outcomes.flatMap { it.calls }, name = "calls of an unparseable answer").isEmpty()
	}

	private val l3Only = ItemPlan(CellScope.NONE, CellScope.NONE, CellScope.ALL, CellScope.NONE, CellScope.NONE)

	/** The deterministic proof of a 3-call cycle, which the live item 4 no longer demands (Issue #1828). */
	@Test
	fun `a scripted L3 cycle of 3 calls, 2 of them accepted actions, closes with a text end in both transports`() {
		val modes = listOf(ToolMode.INLINED_TOOL_CALLS, ToolMode.NATIVE_TOOL_RESULTS)

		val result = harness(runFile(toolModes = modes, items = l3Only), { ScriptedAcceptance.GoodModel() }).runAll().single()

		val outcomes = TrialLedger(out.resolve(PROFILE)).outcomes()
		assertThat(outcomes, name = "one L3 trial per mode").hasSize(modes.size)
		outcomes.forEach { trial ->
			assertThat(trial.calls.map { it.tool }, name = trial.id).isEqualTo(listOf("set_route", "renew_route", "no_op"))
			assertThat(trial.calls.all { it.result != null }, name = "${trial.id}: every call answered").isTrue()
			assertThat(trial.acceptedActions, name = "${trial.id}: accepted actions").isEqualTo(2)
			assertThat(trial.asksForAction, name = "${trial.id}: the message asks for an action").isEqualTo(true)
			assertThat(trial.turns, name = "${trial.id}: turns").isEqualTo(4)
			assertThat(trial.endedWithText, name = "${trial.id}: text end").isTrue()
		}
		assertThat(verdicts(result).getValue("L3")).isEqualTo(setOf(Verdict.PASS))
	}

	/** Koog alone would drop these calls; the V2 agent runs them (Issue #1830), so none is lost. */
	@Test
	fun `a call beside text runs, is legal and no lost call is counted`() {
		val modes = listOf(ToolMode.INLINED_TOOL_CALLS, ToolMode.NATIVE_TOOL_RESULTS)
		val run = runFile(toolModes = modes, items = l3Only.copy(l1 = CellScope.ALL, l2 = CellScope.ALL))

		val result = harness(run, { ScriptedAcceptance.TextBesideCallsModel() }).runAll().single()

		val outcomes = TrialLedger(out.resolve(PROFILE)).outcomes()
		assertThat(outcomes, name = "trials").isNotEmpty()
		outcomes.forEach { trial ->
			assertThat(trial.modelCalls.filter { it.lost }, name = "${trial.id}: lost").isEmpty()
			assertThat(trial.modelCalls.all { it.legal }, name = "${trial.id}: legal").isTrue()
			assertThat(trial.modelCalls.all { it.result != null }, name = "${trial.id}: every call answered").isTrue()
		}
		assertThat(outcomes.filter { it.item == TrialItem.L3 }.map { it.modelCalls.size }, name = "L3 calls")
			.isEqualTo(listOf(3, 3))
		val verdicts = verdicts(result)
		listOf("L1", "L2", "L3").forEach { assertThat(verdicts[it], name = it).isEqualTo(setOf(Verdict.PASS)) }
		result.passLines.filter { it.item in setOf("L1", "L2", "L3") }.forEach {
			assertThat(it.figure, name = "${it.item} ${it.cell} ${it.tool}").contains(" 0 lost calls")
		}
	}

	@Test
	fun `L3 of a model that never makes 2 actions in a cycle is not measured`() {
		val run = runFile(items = l3Only.copy(l1 = CellScope.ALL))

		val result = harness(run, { ScriptedAcceptance.GoodModel(renews = false) }).runAll().single()

		assertThat(verdicts(result).getValue("L1"), name = "L1").isEqualTo(setOf(Verdict.PASS))
		assertThat(verdicts(result).getValue("L3"), name = "L3").isEqualTo(setOf(Verdict.NOT_MEASURED))
	}

	@Test
	fun `L3 fails a model that answers Done with no call`() {
		val run =
			runFile(
				toolModes = listOf(ToolMode.INLINED_TOOL_CALLS),
				items = ItemPlan(CellScope.NONE, CellScope.NONE, CellScope.ALL, CellScope.NONE, CellScope.NONE)
			)

		val result = harness(run, { ScriptedAcceptance.DoneModel() }).runAll().single()

		assertThat(verdicts(result).getValue("L3")).isEqualTo(setOf(Verdict.FAIL))
	}

	@Test
	fun `a model that fails in the transport is rerun twice and its sets are void`() {
		val failing = ScriptedAcceptance.TransportFailingModel()
		val run =
			runFile(
				toolModes = listOf(ToolMode.INLINED_TOOL_CALLS),
				items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE)
			)

		val result = harness(run, { failing }).runAll().single()

		assertThat(
			result.passLines
				.filter { it.item == "L1" }
				.map { it.verdict }
				.toSet()
		).isEqualTo(setOf(Verdict.VOID))
		assertThat(result.voidSets.map { it.reruns }.toSet()).isEqualTo(setOf(AcceptanceRules.MAX_RERUNS + 1))
	}

	@Test
	fun `an HTTP 500 after a model answer keeps the trial and counts no rerun`() {
		val run =
			runFile(
				toolModes = listOf(ToolMode.INLINED_TOOL_CALLS),
				items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE)
			)

		val result = harness(run, { ScriptedAcceptance.FailsAfterOutputModel() }).runAll().single()

		val ledger = TrialLedger(out.resolve(PROFILE))
		assertThat(ledger.infra(), name = "reruns").isEmpty()
		assertThat(result.voidSets).isEmpty()
		val outcomes = ledger.outcomes()
		assertThat(outcomes.size, name = "kept trials").isEqualTo(run.tools.size)
		assertThat(outcomes.map { it.failureAfterOutput }.toSet(), name = "noted").isEqualTo(setOf("HTTP 500 on /api/chat"))
	}

	@Test
	fun `a perf run that crashes after model output is kept with its failure and items 6 and 7 are not measured`() {
		val run =
			runFile(
				toolModes = listOf(ToolMode.INLINED_TOOL_CALLS),
				items = ItemPlan(CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.ALL, CellScope.NONE)
			)

		val result =
			harness(run, { ScriptedAcceptance.StallsAfterOutputModel(STALL_AFTER) }, waitBoundSeconds = 1L).runAll().single()

		val item7 = result.passLines.single { it.item == "7" }
		assertThat(item7.verdict, name = item7.figure).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(item7.figure).contains("run failed at cycle")
		val item6 = result.passLines.single { it.item == "6" }
		assertThat(item6.verdict, name = item6.figure).isEqualTo(Verdict.NOT_MEASURED)
		assertThat(TrialLedger(out.resolve(PROFILE)).infra(), name = "reruns").isEmpty()
		val perf =
			Json.decodeFromString(
				PerfRun.serializer(),
				out
					.resolve(PROFILE)
					.resolve("${ToolMode.INLINED_TOOL_CALLS.name}/${TrialNetwork.CERVENY_UJEZD.example}")
					.resolve(ModelAcceptanceHarness.PERF_FILE)
					.readText()
			)
		assertThat(perf.failure, name = "recorded failure").isNotNull()
		assertThat(perf.reachedCycles < perf.plannedCycles, name = "reached ${perf.reachedCycles} < planned").isTrue()
	}

	@Test
	fun `a failed machine-state check stops the run before the first trial`() {
		val good = ScriptedAcceptance.GoodModel()
		val harness = harness(runFile(), { good }, commands = ScriptedAcceptance.Commands(ScriptedAcceptance.PS_TWO_MODELS))

		assertFailure { harness.preflight() }.isInstanceOf<AcceptancePreflightFailedException>().messageContains("ollama ps")
		assertFailure { harness.trials(TrialItem.L1) }.isInstanceOf<AcceptancePreflightFailedException>()
		assertThat(good.requests).isEmpty()
		assertThat(TrialLedger(out.resolve(PROFILE)).outcomes()).isEmpty()
	}

	@Test
	fun `a Modelfile whose num_predict differs from the profile fails the preflight and prints the measured value`() {
		val other = ScriptedAcceptance.ollama(numPredict = 4096)
		try {
			val harness =
				ModelAcceptanceHarness(
					run = runFile(),
					outRoot = out,
					endpoint = other.url("/").toString().trimEnd('/'),
					provenance = Provenance("commit-under-test", "jar-sha256-under-test"),
					wiredRunner = ScriptedAcceptance.Sweep(),
					commands = ScriptedAcceptance.Commands(),
					model = { ScriptedAcceptance.GoodModel() },
					track = { it.tracked() }
				)

			assertFailure { harness.preflight() }.isInstanceOf<AcceptancePreflightFailedException>().messageContains("Modelfile")
			val report =
				Json.decodeFromString(
					PreflightReport.serializer(),
					out.resolve(PROFILE).resolve("preflight.json").readText()
				)
			assertThat(report.lines.single { it.check.startsWith("Modelfile") }.output).contains("num_predict 4096")
		} finally {
			other.shutdown()
		}
	}

	@Test
	fun `a load reply without load_duration passes and records the request's wall time`() {
		val report = preflightAgainst("""{"response":"","done":true,"done_reason":"load"}""").single()

		val line = report.lines.single { it.check == "prewarm load" }
		assertThat(line.output).contains("wall time")
		assertThat(report.loadMs).isNotNull()
	}

	@Test
	fun `a prewarm reply with neither load_duration nor a load reason fails the preflight`() {
		assertFailure { preflightAgainst("""{"response":"","done":true}""") }
			.isInstanceOf(AcceptancePreflightFailedException::class)
			.messageContains("load_duration absent")
	}

	@Test
	fun `a prewarm reply that ends for another reason than a load fails the preflight`() {
		assertFailure { preflightAgainst("""{"response":"","done":true,"done_reason":"stop"}""") }
			.isInstanceOf(AcceptancePreflightFailedException::class)
			.messageContains("load_duration absent")
	}

	@Test
	fun `the prewarm loads the model with the profile's num_ctx`() {
		harness(runFile(), { ScriptedAcceptance.GoodModel() }).preflight()

		val bodies =
			List(ollama.requestCount) {
				ollama.takeRequest()
			}.filter { it.path == "/api/generate" }.map { it.body.readUtf8() }
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byId(PROFILE))
		assertThat(profile.numCtx, name = "shipped num_ctx").isEqualTo(16_384L)
		assertThat(bodies.single()).contains("\"num_ctx\":$RESERVE_NUM_CTX")
	}

	@Test
	fun `a restarted run resumes by trial id and asks the model nothing twice`() {
		val run = runFile(items = ItemPlan(CellScope.BASE, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE))
		val first = ScriptedAcceptance.GoodModel()
		harness(run, { first }).apply {
			preflight()
			trials(TrialItem.L1)
		}
		val again = ScriptedAcceptance.GoodModel()

		harness(run, { again }).trials(TrialItem.L1)

		assertThat(first.requests).isNotEmpty()
		assertThat(again.requests).isEmpty()
		assertThat(TrialLedger(out.resolve(PROFILE)).outcomes().size).isEqualTo(2)
	}

	@Test
	fun `a resumed run with a changed seed list is refused`() {
		harness(runFile(), { ScriptedAcceptance.GoodModel() })

		assertFailure { harness(runFile().copy(samplingSeeds = listOf(7L)), { ScriptedAcceptance.GoodModel() }) }
			.messageContains("seed list")
	}

	@Test
	fun `the wired run total counts the sampling seeds of a JSON_PLAN cell as aiSweep expands them`() {
		// One inlined cell (3 runs) and one JSON_PLAN cell over two sampling seeds (6 runs), one traffic seed.
		val plan = RunPlan.of(runFile().copy(samplingSeeds = listOf(SAMPLING_SEED, SAMPLING_SEED + 1)))

		assertThat(plan.wiredRuns).isEqualTo(AcceptanceRules.WIRED_RUNS + 2 * AcceptanceRules.WIRED_RUNS)
	}

	@Test
	fun `the first request of each cell and item is kept and named in the transport line`() {
		val shared = goodRun()
		val result = shared.results.single()

		result.transport.forEach { line ->
			assertThat(line.firstRequestFiles.size, name = "${line.cell} files ${line.firstRequestFiles}").isEqualTo(4)
			line.firstRequestFiles.forEach {
				assertThat(
					shared
						.profileFile(it)
						.readText(),
					name = it
				).contains("\"messages\"")
			}
		}
		val jsonPlan =
			result.transport
				.single { it.cell.contains("JSON_PLAN") }
				.firstRequestFiles
				.first()
		assertThat(
			shared
				.profileFile(jsonPlan)
				.readText()
		).contains("\"format\"")
	}

	@Test
	fun `the first request that follows a model reply is kept once per item and named in the transport line`() {
		val shared = goodRun()
		val result = shared.results.single()

		val inlined = result.transport.single { it.cell.contains("INLINED_TOOL_CALLS") }
		assertThat(inlined.laterRequestFiles.map { it.substringAfterLast('/') }).isEqualTo(
			listOf("L1", "L2", "L3", "perf").map { "later-request-$it.json" }
		)
		inlined.laterRequestFiles.forEach { file ->
			val assistant =
				Json
					.parseToJsonElement(shared.profileFile(file).readText())
					.jsonObject
					.getValue("messages")
					.jsonArray
					.map { it.jsonObject }
					.filter { it["role"]?.jsonPrimitive?.content == "assistant" }
			// An L2 cycle leads with the harness's injected call: its kept request also carries the model's own reply.
			assertThat(assistant.size, name = "assistant messages of $file").isEqualTo(if ("L2" in file) 2 else 1)
		}
		assertThat(shared.profileFile(ModelAcceptanceHarness.RESULT_MD).readText()).contains("later-request-L1.json")
		// A JSON-plan cycle is one request: no request of it follows a reply.
		assertThat(result.transport.single { it.cell.contains("JSON_PLAN") }.laterRequestFiles).isEmpty()
	}

	@Test
	fun `a resumed run with another jar or another measured model is refused`() {
		harness(runFile(), { ScriptedAcceptance.GoodModel() }).preflight()

		assertFailure { harness(runFile(), { ScriptedAcceptance.GoodModel() }, provenance = Provenance("c", "other-jar")) }
			.messageContains("-PacceptanceOut")
		val otherDigest =
			harness(runFile(), { ScriptedAcceptance.GoodModel() }, ScriptedAcceptance.Commands(digest = "fedcba987654"))
		assertFailure { otherDigest.preflight() }.messageContains("-PacceptanceOut")
	}

	@Test
	fun `one wired run that goes silent late fails item 8, though all three end naturally`() {
		val run = runFile(toolModes = listOf(ToolMode.INLINED_TOOL_CALLS), items = wiredOnly)

		val result =
			harness(run, {
				ScriptedAcceptance.GoodModel()
			}, sweep = ScriptedAcceptance.Sweep(lateRun = ScriptedAcceptance.Sweep.LateRun.SILENT)).runAll().single()

		assertThat(verdicts(result).getValue("8")).isEqualTo(setOf(Verdict.FAIL))
		assertThat(result.passLines.single { it.item == "8" }.figure).contains("3/3 runs ended NATURAL_COMPLETION")
	}

	@Test
	fun `a long skipped offer in a run with an accepted hold becomes a railway review`() {
		val run = runFile(toolModes = listOf(ToolMode.INLINED_TOOL_CALLS), items = wiredOnly)

		val result =
			harness(
				run,
				{ ScriptedAcceptance.GoodModel() },
				sweep = ScriptedAcceptance.Sweep(lateRun = ScriptedAcceptance.Sweep.LateRun.RAILWAY_REVIEW)
			).runAll().single()

		assertThat(verdicts(result).getValue("8")).isEqualTo(setOf(Verdict.RAILWAY_REVIEW))
	}

	@Test
	fun `a wired run whose circuit breaker is open at the end fails item 8`() {
		val run = runFile(toolModes = listOf(ToolMode.INLINED_TOOL_CALLS), items = wiredOnly)

		val result =
			harness(
				run,
				{ ScriptedAcceptance.GoodModel() },
				sweep = ScriptedAcceptance.Sweep(lateRun = ScriptedAcceptance.Sweep.LateRun.BREAKER_OPEN)
			).runAll().single()

		assertThat(verdicts(result).getValue("8")).isEqualTo(setOf(Verdict.FAIL))
	}

	@Test
	fun `a wired run that aborts with no model output is rerun - the rest resume and the exit codes are recorded`() {
		val run = runFile(toolModes = listOf(ToolMode.INLINED_TOOL_CALLS), items = wiredOnly)

		val result =
			harness(run, {
				ScriptedAcceptance.GoodModel()
			}, sweep = ScriptedAcceptance.CrashingSweep(1, runs = 1)).runAll().single()

		assertThat(verdicts(result).getValue("8")).isEqualTo(setOf(Verdict.PASS))
		assertThat(TrialLedger(out.resolve(PROFILE)).infra().size, name = "reruns").isEqualTo(1)
		assertThat(result.wiredExits.values.single(), name = "exit codes").isEqualTo(listOf(0, 0))
		assertThat(
			result.wired.values
				.single()
				.map { it.endCause }
				.toSet()
		).isEqualTo(setOf(RunEndCause.NATURAL_COMPLETION.name))
	}

	@Test
	fun `a wired set that needs more than 2 reruns is void`() {
		val run = runFile(toolModes = listOf(ToolMode.INLINED_TOOL_CALLS), items = wiredOnly).copy(wiredRepeat = 1)

		val result =
			harness(run, {
				ScriptedAcceptance.GoodModel()
			}, sweep = ScriptedAcceptance.CrashingSweep(9)).runAll().single()

		assertThat(verdicts(result).getValue("8")).isEqualTo(setOf(Verdict.VOID))
		assertThat(result.voidSets.single().reruns).isEqualTo(AcceptanceRules.MAX_RERUNS + 1)
		assertThat(
			result.wiredExits.values
				.single()
				.size,
			name = "aiSweep invocations"
		).isEqualTo(AcceptanceRules.MAX_RERUNS + 1)
	}

	@Test
	fun `the Praha corpus runs through the harness without a live model`() {
		val run =
			runFile(
				toolModes = listOf(ToolMode.INLINED_TOOL_CALLS),
				stations = listOf(TrialNetwork.PRAHA_LOW_TRAFFIC.example),
				items = ItemPlan(CellScope.BASE, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE)
			)

		val result = harness(run, { ScriptedAcceptance.GoodModel() }).runAll().single()

		val l1 = result.passLines.filter { it.item == "L1" }
		assertThat(l1.map { it.corpus }.toSet()).isEqualTo(setOf(TrialNetwork.PRAHA_LOW_TRAFFIC.example))
		assertThat(l1.map { it.verdict }.toSet()).isEqualTo(setOf(Verdict.PASS))
	}

	@Test
	fun `the run plan counts the planned calls and has a wall estimate from the profile's p95`() {
		val plan = RunPlan.of(runFile())

		// ThinkingCap: expected p95 36 s; a tool-calling cycle makes at most 2 x maxAgentIterations calls (one adapter
		// retry), a JSON-plan cycle 2 x 1.
		val profile = checkNotNull(DispatcherModelProfiles.shipped.byId(PROFILE))
		assertThat(plan.estimatedWallSeconds).isEqualTo(36L * plan.plannedCycles)
		assertThat(plan.render()).contains("${plan.plannedCalls} calls")
		val tool = plan.lines.first { it.cell.contains("INLINED_TOOL_CALLS") }
		val jsonPlan = plan.lines.first { it.cell.contains("JSON_PLAN") }
		assertThat(tool.calls).isEqualTo(tool.cycles * 2 * profile.maxAgentIterations)
		assertThat(jsonPlan.calls).isEqualTo(jsonPlan.cycles * 2)
		assertThat(plan.wiredRuns).isEqualTo(2 * AcceptanceRules.WIRED_RUNS)
		assertThat(out.resolve(ModelAcceptanceHarness.PLAN_FILE).exists()).isFalse()
	}

	/** The three station cells of Issue #1737 on scripted models: qwen2.5 on vyhybna and Červený Újezd (V2 by override), ThinkingCap on Praha. */
	private fun threeStationRun(trialsPerTool: Int = 1) =
		AcceptanceRunFile(
			profiles = listOf(QWEN, PROFILE),
			toolModes = listOf(ToolMode.INLINED_TOOL_CALLS),
			baseToolMode = ToolMode.INLINED_TOOL_CALLS,
			stations =
				mapOf(
					QWEN to listOf(TrialNetwork.SHUNTING_LOOP_AI.example, TrialNetwork.CERVENY_UJEZD.example),
					PROFILE to listOf(TrialNetwork.PRAHA_LOW_TRAFFIC.example)
				),
			overrides =
				mapOf(
					QWEN to ProfileOverride(promptVariant = PromptVariant.V2),
					PROFILE to ProfileOverride(numCtx = RESERVE_NUM_CTX)
				),
			tools = listOf("set_route", "approve_train"),
			items = ItemPlan(CellScope.ALL, CellScope.ALL, CellScope.ALL, CellScope.ALL, CellScope.ALL),
			trialsPerTool = trialsPerTool,
			l3Cycles = 1,
			samplingSeeds = listOf(SAMPLING_SEED)
		)

	@Test
	fun `the three station cells run on scripted models and each passes every item on its own station`() {
		val results = threeStationsRun().results

		assertThat(results.map { it.profile.id }).isEqualTo(listOf(QWEN, PROFILE))
		val qwen = results.first { it.profile.id == QWEN }
		val thinkingCap = results.first { it.profile.id == PROFILE }
		assertThat(qwen.profile.profileOverrides, name = "qwen2.5 overrides").isEqualTo(listOf("promptVariant"))
		assertThat(thinkingCap.profile.profileOverrides, name = "ThinkingCap overrides").isEqualTo(listOf("numCtx"))
		assertThat(
			qwen.passLines
				.map { it.cell }
				.toSet()
				.filter { "/" in it },
			name = "qwen2.5 cells"
		).isEqualTo(
			listOf(
				"$QWEN/INLINED_TOOL_CALLS/${TrialNetwork.SHUNTING_LOOP_AI.example}",
				"$QWEN/INLINED_TOOL_CALLS/${TrialNetwork.CERVENY_UJEZD.example}"
			)
		)
		assertThat(
			thinkingCap.passLines
				.map { it.cell }
				.toSet()
				.filter { "/" in it },
			name = "ThinkingCap cells"
		).isEqualTo(
			listOf("$PROFILE/INLINED_TOOL_CALLS/${TrialNetwork.PRAHA_LOW_TRAFFIC.example}")
		)
		results.forEach { result ->
			val verdicts = verdicts(result)
			listOf("1", "L1", "L2", "L3", "6", "7", "8").forEach {
				// Item 7 reads `num_predict`: the qwen2.5 profile sets none, so the rule has nothing to read (#1737 finding).
				val expected = if (result.profile.id == QWEN && it == "7") Verdict.NOT_MEASURED else Verdict.PASS
				assertThat(verdicts.getValue(it), name = "${result.profile.id} item $it").isEqualTo(setOf(expected))
			}
			assertThat(
				result.wired.values
					.flatten()
					.map { it.endCause }
					.toSet()
			).isEqualTo(setOf(RunEndCause.NATURAL_COMPLETION.name))
		}
		assertThat(qwen.corpusSha256.keys).isEqualTo(
			setOf(TrialNetwork.SHUNTING_LOOP_AI.example, TrialNetwork.CERVENY_UJEZD.example)
		)
	}

	@Test
	fun `each station cell runs its own wired grid with the station's example and the qwen2_5 variant override`() {
		val grids = threeStationsRun().grids

		assertThat(grids.map { it.axes.example.single() }.toSet()).isEqualTo(
			setOf(
				TrialNetwork.CERVENY_UJEZD.example,
				TrialNetwork.PRAHA_LOW_TRAFFIC.example,
				TrialNetwork.SHUNTING_LOOP_AI.example
			)
		)
		assertThat(grids.filter { it.axes.profile == listOf(QWEN) }.map { it.axes.promptVariant }.toSet())
			.isEqualTo(setOf(listOf("V2")))
		assertThat(grids.single { it.axes.profile == listOf(PROFILE) }.axes.promptVariant).isEqualTo(listOf(""))
	}

	@Test
	fun `a tool with fewer states than trials on vyhybna is not applicable there - no trial runs and the line says so`() {
		val run =
			threeStationRun(trialsPerTool = 7).copy(
				tools = listOf("release_hold"),
				items = ItemPlan(CellScope.ALL, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE)
			)

		val harness = harness(run, { ScriptedAcceptance.GoodModel() }, ScriptedAcceptance.Commands(withQwen = true))
		harness.preflight()
		harness.trials(TrialItem.L1)
		val result = harness.writeResults().first { it.profile.id == QWEN }

		val vyhybna = result.passLines.single { it.item == "L1" && it.cell.endsWith(TrialNetwork.SHUNTING_LOOP_AI.example) }
		assertThat(vyhybna.verdict).isEqualTo(Verdict.NOT_APPLICABLE)
		assertThat(vyhybna.tool).isEqualTo("release_hold")
		assertThat(
			TrialLedger(out.resolve(QWEN)).outcomes().filter { it.cell.endsWith(TrialNetwork.SHUNTING_LOOP_AI.example) }
		).isEmpty()
		val cerveny = result.passLines.single { it.item == "L1" && it.cell.endsWith(TrialNetwork.CERVENY_UJEZD.example) }
		assertThat(cerveny.verdict, name = cerveny.figure).isNotEqualTo(Verdict.NOT_APPLICABLE)
	}

	private val wiredOnly = ItemPlan(CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.NONE, CellScope.ALL)

	private companion object {
		/** The folder of the shared runs: it lives as long as the class, unlike [out]. */
		@TempDir
		@JvmStatic
		lateinit var sharedOut: File

		val sharedRuns = mutableMapOf<String, SharedRun>()

		/** A [ReleaseSpy] holds its last context: do not keep it for the life of the test JVM. */
		@AfterAll
		@JvmStatic
		fun dropSharedRuns() = sharedRuns.clear()

		const val PROFILE = "thinkingcap-qwen-dispatcher"
		const val QWEN = "qwen25-7b-instruct"
		const val RESERVE_NUM_CTX = 20_480L
		const val SAMPLING_SEED = 11L
		const val STALL_AFTER = 10
		const val WAIT_BOUND_SECONDS = 30L
	}
}
