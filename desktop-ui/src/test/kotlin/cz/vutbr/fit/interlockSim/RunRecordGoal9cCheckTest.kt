/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.9 (Issue #1641): the run record holds what Goal 9C learning needs.
 */
package cz.vutbr.fit.interlockSim

import assertk.all
import assertk.assertThat
import assertk.assertions.containsAtLeast
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.agents.StationCapacity
import cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandStreamRecord
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import cz.vutbr.fit.interlockSim.dispatcher.planner.PlannerCapabilities
import cz.vutbr.fit.interlockSim.dispatcher.planner.RecordedCommandRecord
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TEST_MODELFILE_SHA256
import cz.vutbr.fit.interlockSim.testutil.closedOllamaEndpointModule
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import cz.vutbr.fit.interlockSim.timetable.ArrivalDisturbance
import cz.vutbr.fit.interlockSim.timetable.PrahaPeakTimetable
import cz.vutbr.fit.interlockSim.timetable.TrafficIdentity
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.test.get
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The run-record check of Goal 9B for Goal 9C (Issue #1641, R14: check only, no learning): a run of the #1489 example
 * `prahaHlavniNadraziPeakAI`, read back through the production reader (`DefaultRunSnapshotStore.readAll`), holds per
 * command, per run and per train what later learning needs. No live model drives the example (R51): the Ollama
 * endpoint of this test's Koin module is a closed local port.
 *
 * Two cases (qa-engineer ruling of 2026-12-14):
 * - **S, scripted**, traffic seeds 0 and 1: the example's LLM wiring with a scripted source ([ScriptedLlmSource]) in
 *   place of the model. The script is the production rule-based planner, re-authored `LLM`, plus three commands of its
 *   own: one route request it asks with `request_route` instead of `reserve_path`, one route request from an endpoint
 *   that does not exist (refused, with its typed denial) and one release of a train that has left. The cycles go over
 *   the routed path ([cz.vutbr.fit.interlockSim.dispatcher.routing.RoutingHandOff]), so the command stream is the
 *   production one.
 * - **M, model identity**, the registered example unmodified with Ollama unreachable and the test modules' Modelfile
 *   hash fake: the model identity and the four traffic keys come from the real wiring, not from the test binding.
 *
 * The per-command assertions do not depend on the command kind, so the kinds #1639 adds (a hold, a release of a hold,
 * a renewal, an emergency cancel) fit without change once they are in the tree; a coverage guard fails when a kind
 * the script emitted is missing from the record. The tool surface (`toolSurface`, `toolNames`) and the profile id and
 * model digest of #1587 are not in this tree (chain X); they are checked when chain X and Y are merged.
 */
@Tag("integration-test")
@DisplayName("Run record for Goal 9C (#1641): per command, per run and per train, read back through the reader")
class RunRecordGoal9cCheckTest : KoinTestBase() {
	private companion object {
		/** Long enough for at least two trains through entry, a station track and exit on both seeds. */
		const val SCRIPTED_HORIZON = "1200"

		/** A short horizon for the model-identity case: only the identity is asserted. */
		const val MODEL_HORIZON = "60"

		/** The 50 repetitions of the traffic-seed-0 proof of #1713 (the issue's 50/50 acceptance count). */
		const val SEED_0_REPEATS = 50

		const val SCRIPT_NAME = "goal9c-record-check"

		/** An endpoint name no Praha network element has: its route request is refused. */
		const val UNKNOWN_ENDPOINT = "NoSuchSignal"

		/**
		 * The command kinds the script must emit, so no per-command assertion passes on an empty kind. Join checklist
		 * (chain X+Y, kotlin-tech-lead review of #1687): once the V2 tools of #1639 are in the base, `RecordCheckScript`
		 * and this set gain `HoldTrain`, `ReleaseHold`, `RenewRoute` and the emergency cancel.
		 */
		val REQUIRED_KINDS = setOf("ApproveTrain", "ReservePath", "RequestRoute", "CancelTrainRoutes")
	}

	override fun getTestModule(): Module = module { includes(testModuleFull) }

	/** R51: the closed Ollama port wins over whatever the included modules bind (as in [PrahaPeakArmsRunTest]). */
	override fun getOverrideModule(): Module = closedOllamaEndpointModule

	/**
	 * The scripted source: the rule-based planner's decisions, plus one `request_route` in place of the first
	 * `reserve_path`, a route request from [UNKNOWN_ENDPOINT] and one release of the first train that left. Records
	 * the high-level kinds it emitted for the coverage guard.
	 *
	 * Issue #1713: the routing thread posts a cycle's batch after the barrier released the drain, so under load a
	 * batch can be drained more than K control steps after its snapshot and is refused whole `STALE_SNAPSHOT`
	 * (`LowLevelDrain`), which carries no conflict element. The unknown endpoint is therefore asked again, one
	 * request at a time, until [recorder] holds its refusal at the drain with the conflict element.
	 */
	private class RecordCheckScript(
		private val rules: DispatcherPlanner,
		private val recorder: DispatcherRunRecorder
	) : DispatcherPlanner {
		override val capabilities: PlannerCapabilities get() = rules.capabilities
		val emittedKinds: MutableSet<String> = ConcurrentHashMap.newKeySet()
		private val seen = linkedSetOf<String>()
		private var asked = false
		private var unknownEndpointAsks = 0
		private var unknownEndpointRefusedWithConflict = false
		private var released = false

		override suspend fun plan(observation: DispatchObservation): List<HighLevelCommand> {
			val decisions = rules.plan(observation).map(::askOnce).toMutableList()
			val present =
				observation.snapshot.trainPositions
					.map { it.trainId }
					.toSet()
			if (present.isNotEmpty() && askUnknownEndpointAgain()) {
				decisions += HighLevelCommand.RequestRoute(present.first(), UNKNOWN_ENDPOINT, UNKNOWN_ENDPOINT)
				unknownEndpointAsks++
			}
			val left = seen - present
			if (!released && left.isNotEmpty()) {
				decisions += HighLevelCommand.CancelTrainRoutes(left.first())
				released = true
			}
			seen += present
			decisions.forEach { emittedKinds += it::class.simpleName!! }
			emittedKinds -= "NoOp"
			return decisions
		}

		/**
		 * Whether to ask the unknown endpoint (again): until a refusal of it carries its conflict element, and only
		 * once every earlier ask has its denial, so no two asks are in flight at once.
		 */
		private fun askUnknownEndpointAgain(): Boolean {
			if (unknownEndpointRefusedWithConflict) return false
			val denials =
				recorder
					.snapshot()
					.denials
					.orEmpty()
					.filter { it.from == UNKNOWN_ENDPOINT }
			unknownEndpointRefusedWithConflict = denials.any { it.conflictKind != null }
			return !unknownEndpointRefusedWithConflict && denials.size == unknownEndpointAsks
		}

		private fun askOnce(decision: HighLevelCommand): HighLevelCommand {
			if (asked || decision !is HighLevelCommand.ReservePath) return decision
			asked = true
			return HighLevelCommand.RequestRoute(decision.train, decision.fromSemaphoreName, decision.toTargetName)
		}
	}

	/** Runs [build] as `example` mode does, with [runsRoot] as the runs root; returns the one run JSON written. */
	private fun runAndRead(
		runsRoot: Path,
		example: String,
		horizon: String,
		build: () -> DefaultSimulationContext
	): DispatcherRunSnapshot {
		val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
		try {
			get<Main>().runExampleContext(build(), horizon.toDouble(), example)
		} finally {
			if (previous == null) {
				System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
			} else {
				System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
			}
		}
		return DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
	}

	@ParameterizedTest(name = "traffic seed {0}")
	@ValueSource(longs = [0L, 1L])
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a scripted run of the peak LLM example records what Goal 9C needs`(
		seed: Long,
		@TempDir runsRoot: Path
	) = assertScriptedRunRecord(seed, runsRoot)

	/**
	 * Issue #1713: traffic seed 0 repeated 50 times (the issue's 50/50 acceptance count), one run each, to prove the
	 * unknown-endpoint refusal records `conflictKind` and `conflictAt` every time, also with the machine loaded. The
	 * replay-traffic check of #1641 stays with the light test: the proof here is the conflict element, and the light
	 * parameterized cases already carry the replay assertion. Manual-only (`heavy-test`).
	 */
	@Tag("heavy-test")
	@RepeatedTest(value = SEED_0_REPEATS, name = "traffic seed 0, repetition {currentRepetition}/{totalRepetitions}")
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `a scripted run of traffic seed 0 records the unknown-endpoint conflict on every repetition`(
		@TempDir runsRoot: Path
	) = assertScriptedRunRecord(0L, runsRoot, withReplayTrafficCheck = false)

	private fun assertScriptedRunRecord(
		seed: Long,
		runsRoot: Path,
		withReplayTrafficCheck: Boolean = true
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI
		val args = arrayOf("example", example, SCRIPTED_HORIZON, seed.toString())
		var script: RecordCheckScript? = null
		val snapshot =
			runAndRead(runsRoot, example, SCRIPTED_HORIZON) {
				get<ExampleRegistry>().llmShuntingLoopExample(
					get(),
					args,
					BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
					prahaPeakTrafficOf(args),
					ScriptedLlmSource(SCRIPT_NAME) { context, loop ->
						val rules = context.scope.get<DispatcherPlanner> { parametersOf(StationCapacity(loop.stationCapacity)) }
						RecordCheckScript(rules, context.scope.get<DispatcherRunRecorder>()).also { script = it }
					}
				) as DefaultSimulationContext
			}
		val stream = checkNotNull(snapshot.commandStream) { "the LLM wiring records its command stream" }
		val emitted = checkNotNull(script).emittedKinds

		assertThat(snapshot.commandSource, name = "command source")
			.isEqualTo(CommandSource(CommandSourceKind.SCRIPTED, SCRIPT_NAME))
		assertThat(snapshot.params.model, name = "recorded model").isEqualTo("scripted:$SCRIPT_NAME")
		assertPerCommand(snapshot, stream, emitted)
		assertPerRun(snapshot, stream, seed)
		assertPerTrain(snapshot, stream)
		if (withReplayTrafficCheck) assertReplayCarriesTheSameTraffic(example, stream, seed)
	}

	@Test
	@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	fun `the unmodified peak LLM example records the model identity and the traffic keys`(
		@TempDir runsRoot: Path
	) {
		val example = ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI
		val factory = checkNotNull(get<ExampleRegistry>().examples[example]) { "$example is not registered" }
		val snapshot =
			runAndRead(runsRoot, example, MODEL_HORIZON) {
				factory(get(), arrayOf("example", example, MODEL_HORIZON, "1")) as DefaultSimulationContext
			}

		val profile = checkNotNull(snapshot.modelProfile) { "modelProfile recorded" }
		assertThat(profile.tag, name = "model tag").isEqualTo(get<OllamaExecutorConfig>().modelName)
		assertThat(profile.modelfileSha256, name = "Modelfile hash").isEqualTo(TEST_MODELFILE_SHA256)
		assertThat(snapshot.trafficSeed, name = "trafficSeed").isEqualTo(1L)
		assertThat(snapshot.trafficSeed, name = "trafficSeed = ReplayHeader.seed")
			.isEqualTo(checkNotNull(snapshot.commandStream) { "command stream" }.header.seed)
		assertThat(snapshot.timetableRevision, name = "timetableRevision").isEqualTo(PrahaPeakTimetable.REVISION)
		assertThat(snapshot.timetableLevel, name = "timetableLevel").isEqualTo(PrahaPeakTimetable.Level.PEAK.name)
		assertThat(snapshot.disturbanceRange, name = "disturbanceRange").isEqualTo("NORMAL")
	}

	/**
	 * Per command, whatever its kind: author, seq, cycle id, the ticks O, N and D, the result and the low-level form;
	 * one outcome per parent (#1572); the typed denial of every refused command; the coverage guard.
	 */
	private fun assertPerCommand(
		snapshot: DispatcherRunSnapshot,
		stream: CommandStreamRecord,
		emitted: Set<String>
	) {
		val commands = stream.commands
		assertThat(commands, name = "recorded commands").isNotEmpty()
		assertThat(commands.map { it.seq }, name = "seq in drain order").isEqualTo(commands.map { it.seq }.sorted())
		assertThat(commands.map { it.seq }.toSet().size, name = "distinct seqs").isEqualTo(commands.size)
		commands.forEach { command ->
			val emergency = command.author == ActionAuthor.EMERGENCY_SYSTEM.name
			assertThat(command, name = "command ${command.seq}").all {
				transform { it.author }.isNotNull()
				transform { it.observedAt <= it.snapshotAt && it.snapshotAt <= it.drainedAt }.isTrue()
				transform { it.result.isNotBlank() }.isTrue()
				transform { it.lowLevel.isNotEmpty() }.isTrue()
				transform { (it.parentSeq == null) == emergency && (it.command == null) == emergency }.isTrue()
				transform { !emergency || it.emergencyPostedTick != null }.isTrue()
			}
			if (!emergency) assertThat(command.author, name = "author of ${command.seq}").isEqualTo(ActionAuthor.LLM.name)
		}
		// #1572: one outcome per parent command; the parent seq numbers the parents within their cycle.
		val parents = commands.filter { it.parentSeq != null }.groupBy { it.cycleId to it.parentSeq }
		parents.forEach { (parent, outcomes) ->
			assertThat(outcomes.size, name = "outcomes of parent $parent").isEqualTo(1)
		}
		// Coverage guard: the script emitted every required kind, and the record holds every kind the script emitted.
		val recordedKinds = commands.mapNotNull { it.command?.firstOrNull() }.toSet()
		assertThat(emitted, name = "kinds the script emitted").containsAtLeast(*REQUIRED_KINDS.toTypedArray())
		assertThat(recordedKinds, name = "kinds in the record").containsAtLeast(*emitted.toTypedArray())
		val asked =
			commands.filter {
				it.command?.firstOrNull() == "RequestRoute" &&
					it.command?.getOrNull(2) != UNKNOWN_ENDPOINT
			}
		assertThat(asked, name = "the request_route asked in place of a reserve_path").isNotEmpty()
		assertTypedDenials(snapshot, commands)
	}

	/** Every refused command has its typed denial: code, class and stage, and the facts its denial carries. */
	private fun assertTypedDenials(
		snapshot: DispatcherRunSnapshot,
		commands: List<RecordedCommandRecord>
	) {
		val codes = DenialCode.entries.map { it.name }.toSet()
		val denials = checkNotNull(snapshot.denials) { "denials recorded" }
		val refused = commands.filter { it.result in codes }
		val unknownEndpoint = refused.filter { it.command?.getOrNull(2) == UNKNOWN_ENDPOINT }
		assertThat(unknownEndpoint, name = "the refused request from $UNKNOWN_ENDPOINT").isNotEmpty()
		refused.forEach { command ->
			val train = command.command?.getOrNull(1)
			val denial = denials.firstOrNull { it.code == command.result && it.trainId == train }
			assertThat(denial, name = "typed denial of command ${command.seq} (${command.result})").isNotNull()
			assertThat(checkNotNull(denial).denialClass.isNotBlank(), name = "class").isTrue()
			assertThat(denial.stage.isNotBlank(), name = "stage").isTrue()
			assertThat(denial.author, name = "denial author").isEqualTo(command.author)
		}
		// #1713: an ask drained stale is refused STALE_SNAPSHOT before the endpoint is looked at; every other refusal
		// of the unknown endpoint carries its conflict element, and the script asks until one does.
		val endpointDenials = denials.filter { it.from == UNKNOWN_ENDPOINT }
		val (stale, resolved) = endpointDenials.partition { it.code == DenialCode.STALE_SNAPSHOT.name }
		assertThat(resolved, name = "refusals of the unknown endpoint that were not stale").isNotEmpty()
		resolved.forEach { endpointDenial ->
			assertThat(endpointDenial.conflictKind, name = "conflictKind of the unknown endpoint").isNotNull()
			assertThat(endpointDenial.conflictAt, name = "conflictAt of the unknown endpoint").isEqualTo(UNKNOWN_ENDPOINT)
		}
		stale.forEach { staleDenial ->
			assertThat(staleDenial.n, name = "N of a stale refusal").isNotNull()
			assertThat(staleDenial.d, name = "D of a stale refusal").isNotNull()
		}
	}

	/** Per run: the four traffic keys of #1641, the traffic seed equal to the replay header's and apart from the LLM's. */
	private fun assertPerRun(
		snapshot: DispatcherRunSnapshot,
		stream: CommandStreamRecord,
		seed: Long
	) {
		assertThat(snapshot.trafficSeed, name = "trafficSeed").isEqualTo(seed)
		assertThat(snapshot.trafficSeed, name = "trafficSeed = ReplayHeader.seed").isEqualTo(stream.header.seed)
		assertThat(snapshot.params.seed, name = "LLM sampling seed of a scripted run").isNull()
		assertThat(snapshot.timetableRevision, name = "timetableRevision").isEqualTo(PrahaPeakTimetable.REVISION)
		assertThat(snapshot.timetableLevel, name = "timetableLevel").isEqualTo(PrahaPeakTimetable.Level.PEAK.name)
		assertThat(snapshot.disturbanceRange, name = "disturbanceRange").isEqualTo("NORMAL")
	}

	/**
	 * Per train: at least two trains through entry, a station track and exit; each exit names its InOut and joins its
	 * planned stop through the stream's train list (`T<n>` is the n-th name of [CommandStreamRecord.trains]).
	 */
	private fun assertPerTrain(
		snapshot: DispatcherRunSnapshot,
		stream: CommandStreamRecord
	) {
		val exits = stream.outcome.exits
		val stops = checkNotNull(snapshot.railwayOutcome.stationTrackUses) { "stationTrackUses recorded" }
		assertThat(exits.size, name = "trains out by their exits").isGreaterThanOrEqualTo(2)
		exits.forEach { exit ->
			assertThat(exit.inOut.isNotBlank(), name = "exit InOut of ${exit.train}").isTrue()
			val ordinal = exit.train.removePrefix("T").toInt()
			assertThat(ordinal, name = "ordinal of ${exit.train}").isLessThanOrEqualTo(stream.trains.size)
			val name = stream.trains[ordinal - 1]
			val stop = stops.firstOrNull { it.trainId == name }
			assertThat(stop, name = "planned stop of ${exit.train} ($name)").isNotNull()
			assertThat(checkNotNull(stop).usedTrack.isNotBlank(), name = "station track used by $name").isTrue()
		}
	}

	/** A replay of the recording rebuilds the traffic of the run, so a replayed run carries the same four keys. */
	private fun assertReplayCarriesTheSameTraffic(
		example: String,
		stream: CommandStreamRecord,
		seed: Long
	) {
		val replay = get<ExampleRegistry>().replayContext(get(), example, stream.toRecording()) as DefaultSimulationContext
		try {
			assertThat(replay.scope.publishedOrNull<TrafficIdentity>(), name = "replay traffic").isEqualTo(
				TrafficIdentity.timetable(seed, PrahaPeakTimetable.Level.PEAK, ArrivalDisturbance.Normal(seed))
			)
		} finally {
			replay.close()
		}
	}
}
