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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.acceptance.ModelAcceptanceHarness
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The CI check of the V2 trial corpus and runner (Issue #1630), with no model (Ollama unreachable: the model is a
 * [okhttp3.mockwebserver.MockWebServer]): the corpus loads, every message is rebuilt from its script step with the
 * recorded hash, the judge reads a scripted reply, and a replayed legal call reaches the drain once with one outcome
 * per parent.
 */
@DisplayName(
	"The V2 trial corpus rebuilds, the judge reads a reply and a replayed call reaches the drain (Issue #1630)"
)
class V2TrialCorpusCiTest : DispatcherKoinTestBase() {
	private val corpus = V2TrialCorpus.load()

	/**
	 * Every cycle of [network], rebuilt by the first case that asks for it and read by the others: a rebuild takes
	 * seconds, and these cases differ only in what they assert (Issue #1821). A rebuild that throws is not kept, so
	 * every case that reads it fails, each with the cause.
	 */
	private fun rebuiltCycles(network: TrialNetwork): List<V2TrialCorpus.Cycle> =
		sharedCycles.getOrPut(network) { V2TrialCorpus.rebuildAll(network) { it.tracked() } }

	private fun rebuiltCyclesByStep(network: TrialNetwork): Map<Pair<Long, Long>, V2TrialCorpus.Cycle> =
		rebuiltCycles(network).associateBy { it.seed to it.tick }

	@Test
	fun `the corpus loads with 20 entries per V2 tool`() {
		assertThat(corpus.groupingBy { it.targetTool }.eachCount())
			.isEqualTo(V2TrialCorpus.TOOLS.associateWith { V2TrialCorpus.PER_TOOL })
		corpus.forEach {
			assertThat(it.scriptId).isEqualTo(CorpusScript.SCRIPT_ID)
			assertThat(TrialNetwork.CERVENY_UJEZD.corpusSeeds).contains(it.seed)
		}
	}

	@Test
	fun `every corpus message is rebuilt from its script step with the recorded hash`() {
		val cycles = rebuiltCyclesByStep(TrialNetwork.CERVENY_UJEZD)

		corpus.forEach { entry ->
			val cycle = cycles[entry.seed to entry.step]
			assertThat(cycle, name = "cycle of $entry").isNotNull()
			assertThat(V2TrialCorpus.sha256(cycle!!.canonicalMessage), name = "hash of $entry").isEqualTo(entry.messageSha256)
			assertThat(cycle.selects(entry.targetTool), name = "${entry.targetTool} target at ${entry.step}").isTrue()
		}
		assertThat(
			l3Eligible(corpus) {
				cycles[it.seed to it.step]
			},
			name = "L3-eligible corpus cycles"
		).isEqualTo(CU_L3_ELIGIBLE)
		assertThat(l2WithoutAction(corpus, cycles), name = "L2 messages that ask for no action").isEqualTo(CU_L2_NO_ACTION)
	}

	@Test
	fun `the Praha low-traffic corpus loads with 20 entries per V2 tool and every message is rebuilt with its hash`() {
		val praha = V2TrialCorpus.load(TrialNetwork.PRAHA_LOW_TRAFFIC)
		val cycles = rebuiltCyclesByStep(TrialNetwork.PRAHA_LOW_TRAFFIC)

		assertThat(praha.groupingBy { it.targetTool }.eachCount())
			.isEqualTo(V2TrialCorpus.TOOLS.associateWith { V2TrialCorpus.PER_TOOL })
		praha.forEach { entry ->
			assertThat(entry.example).isEqualTo(TrialNetwork.PRAHA_LOW_TRAFFIC.example)
			val cycle = cycles[entry.seed to entry.step]
			assertThat(cycle, name = "cycle of $entry").isNotNull()
			assertThat(V2TrialCorpus.sha256(cycle!!.canonicalMessage), name = "hash of $entry").isEqualTo(entry.messageSha256)
			assertThat(entry.targetTool in cycle.legalTools, name = "${entry.targetTool} legal at ${entry.step}").isTrue()
		}
		assertThat(l3Eligible(praha) { cycles[it.seed to it.step] }, name = "L3-eligible corpus cycles")
			.isEqualTo(PRAHA_L3_ELIGIBLE)
		assertThat(l2WithoutAction(praha, cycles), name = "L2 messages that ask for no action")
			.isEqualTo(PRAHA_L2_NO_ACTION)
	}

	@Test
	fun `the vyhybna corpus has up to 20 entries per V2 tool and every message is rebuilt with its hash`() {
		val network = TrialNetwork.SHUNTING_LOOP_AI
		val vyhybna = V2TrialCorpus.load(network)
		val cycles = rebuiltCyclesByStep(network)

		val counts = vyhybna.groupingBy { it.targetTool }.eachCount()
		assertThat(counts.values.max(), name = "entries of a tool").isLessThanOrEqualTo(V2TrialCorpus.PER_TOOL)
		assertThat(counts.keys, name = "tools with an entry").isEqualTo(V2TrialCorpus.TOOLS.toSet())
		vyhybna.forEach { entry ->
			assertThat(entry.example).isEqualTo(network.example)
			assertThat(entry.scriptId).isEqualTo(network.scriptId)
			val cycle = cycles[entry.seed to entry.step]
			assertThat(cycle, name = "cycle of $entry").isNotNull()
			assertThat(V2TrialCorpus.sha256(cycle!!.canonicalMessage), name = "hash of $entry").isEqualTo(entry.messageSha256)
			assertThat(cycle.selects(entry.targetTool, network), name = "${entry.targetTool} target at ${entry.step}").isTrue()
		}
		assertThat(
			V2TrialCorpus.notApplicableTools(network, V2TrialCorpus.PER_TOOL),
			name = "tools with fewer than 20 states on vyhybna"
		).isEqualTo(VYHYBNA_NOT_APPLICABLE)
		assertThat(
			V2TrialCorpus.sha256(V2TrialCorpus::class.java.getResource(V2TrialCorpus.resourceOf(network))!!.readText())
		).isEqualTo(VYHYBNA_CORPUS_SHA256)
		assertThat(l2WithoutAction(vyhybna, cycles), name = "L2 messages that ask for no action")
			.isEqualTo(VYHYBNA_L2_NO_ACTION)
	}

	@Test
	fun `no rebuilt message of any station reports an applied set_route and offers the same again`() {
		val contradictions =
			TrialNetwork.entries.flatMap { network ->
				rebuiltCycles(network).flatMap { cycle ->
					val message = cycle.canonicalMessage
					val applied =
						APPLIED_SET_ROUTE.findAll(message).map { it.groupValues[1] to it.groupValues[2] }.toSet()
					OFFER
						.findAll(message)
						.map { it.groupValues[1] to it.groupValues[2] }
						.filter { it in applied }
						.map { "${network.example} seed ${cycle.seed} tick ${cycle.tick}: ${it.first} to ${it.second}" }
						.toList()
				}
			}

		assertThat(contradictions, name = "routes reported applied and offered again").isEmpty()
	}

	@Test
	fun `every committed approve_train entry rebuilds to a message that asks for an approval`() {
		val withoutRow =
			TrialNetwork.entries.flatMap { network ->
				val cycles = rebuiltCyclesByStep(network)
				V2TrialCorpus
					.load(network)
					.filter { it.targetTool == "approve_train" }
					.filterNot { APPROVE_ROW in cycles[it.seed to it.step]?.canonicalMessage.orEmpty() }
					.map { "${it.example} seed ${it.seed} step ${it.step}" }
			}

		assertThat(withoutRow, name = "approve_train entries with no approvable train").isEmpty()
	}

	/**
	 * The distinct cycles of [corpus] that offer at least 3 legal actions, the L3 entries of Issue #1631: at least the
	 * 20 cycles of an L3 set on each corpus.
	 */
	private fun l3Eligible(
		corpus: List<CorpusEntry>,
		cycleOf: (CorpusEntry) -> V2TrialCorpus.Cycle?
	): Int =
		corpus.distinctBy { it.seed to it.step }.count {
			(cycleOf(it)?.legalActions ?: 0) >= V2TrialCorpus.LEGAL_ACTION_CAP
		}

	/** The seed and step of each of the 20 L2 messages of [corpus] that asks for no action (Issue #1828). */
	private fun l2WithoutAction(
		corpus: List<CorpusEntry>,
		cycles: Map<Pair<Long, Long>, V2TrialCorpus.Cycle>
	): List<Pair<Long, Long>> =
		ModelAcceptanceHarness
			.l2Entries(corpus, V2TrialCorpus.PER_TOOL)
			.map { it.seed to it.step }
			.filterNot { TrialJudge.asksForAction(cycles.getValue(it).canonicalMessage) }

	@Test
	fun `the judge reads a scripted reply and a replayed legal call reaches the drain once`() {
		val entry = corpus.first { it.targetTool == "set_route" }
		val runner = V2TrialRunner(track = { it.tracked() })

		val record = runner.trial(entry, RefusedThenNextSection())

		assertThat(record.messageMatches, name = "rebuilt message").isTrue()
		val (refused, legal) = record.calls
		assertThat(refused.legal).isFalse()
		assertThat(refused.preCheckCode).isEqualTo("UNKNOWN_TRAIN")
		assertThat(refused.result.orEmpty()).contains("REFUSED (UNKNOWN_TRAIN, NEVER)")
		assertThat(legal.legal, name = "the NEXT SECTION call: $legal").isTrue()
		assertThat(record.correctedAfterDenial).isEqualTo(true)
		assertThat(record.targetCalled).isTrue()
		assertThat(record.defects()).isEmpty()

		val replayed = runner.replay(record)

		val replay = checkNotNull(replayed.replay)
		assertThat(replay.accepted, name = "accepted").isEqualTo(1)
		assertThat(replay.drainedParents, name = "drained parents").isEqualTo(1)
		assertThat(replay.outcomesById.values.toList(), name = "outcomes per parent").isEqualTo(listOf(1))
		assertThat(replayed.defects()).isEmpty()
	}

	@Test
	fun `in the native tool mode the result reaches the model as role tool and the judge reads the same calls`() {
		val entry = corpus.first { it.targetTool == "set_route" }
		val inlined = V2TrialRunner(track = { it.tracked() }).trial(entry, RefusedThenNextSection())
		val backend = RefusedThenNextSection()

		val native = V2TrialRunner(toolMode = ToolMode.NATIVE_TOOL_RESULTS, track = { it.tracked() }).trial(entry, backend)

		assertThat(native.messageMatches, name = "rebuilt message").isTrue()
		assertThat(native.calls).isEqualTo(inlined.calls)
		assertThat(native.correctedAfterDenial).isEqualTo(true)
		val lastRole =
			Json
				.parseToJsonElement(checkNotNull(backend.secondTurnBody) { "no second turn" })
				.jsonObject
				.getValue("messages")
				.jsonArray
				.last()
				.jsonObject
				.getValue("role")
				.jsonPrimitive
				.content
		assertThat(lastRole).isEqualTo("tool")
	}

	@Test
	fun `on Praha a set_route without via to a target that several routes reach is judged illegal AMBIGUOUS_TARGET`() {
		val network = TrialNetwork.PRAHA_LOW_TRAFFIC
		var ambiguous: TrialJudge.Judged? = null
		lateinit var run: V2TrialRun
		val script =
			lazy { CorpusScript(run, network.holdEvery, network.admitCap, network.learnVia, network.routeHeldTrain) }
		run =
			V2TrialRun(
				V2TrialCorpus.horizonOf(network),
				object : ModelBackend {
					override fun chat(turn: ChatTurn): String = script.value.chat(turn)
				},
				track = { it.tracked() },
				network = network,
				jsonPlanFrom = Long.MAX_VALUE,
				trafficSeed = network.corpusSeeds.first()
			)
		run.onCycle = { _, _ ->
			if (ambiguous == null) ambiguous = firstAmbiguousSetRoute(run)
		}

		run.start()

		val judged = checkNotNull(ambiguous) { "no ambiguous set_route on the Praha low-traffic run" }
		assertThat(judged.arguments.containsKey("via"), name = "via in $judged").isFalse()
		assertThat(judged.preCheckCode, name = "pre-check of $judged").isEqualTo("AMBIGUOUS_TARGET")
		assertThat(judged.legal, name = "legal of $judged").isFalse()
	}

	/** The first `set_route` without `via` of an active train that the judge refuses `AMBIGUOUS_TARGET`, or `null`. */
	private fun firstAmbiguousSetRoute(run: V2TrialRun): TrialJudge.Judged? {
		val snapshot = run.snapshot()
		val held = run.heldTrains()
		val targets =
			run.routeTable.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.flatMap { listOfNotNull(it.toName, it.stationTrackName) }
				.distinct()
		return snapshot.snapshot.trainPerceptions
			.asSequence()
			.flatMap { train ->
				targets.asSequence().map { target ->
					val arguments = mapOf("train" to train.trainId, "target" to target)
					TrialJudge.judge("set_route", arguments, snapshot, run.routeTable, held, emptySet())
				}
			}.firstOrNull { it.preCheckCode == "AMBIGUOUS_TARGET" }
	}

	/** A scripted model: a `set_route` of an unknown train, then the NEXT SECTION the message offers, then done. */
	private class RefusedThenNextSection : ModelBackend {
		private val ids = AtomicInteger()

		/** The request body of the target cycle's second turn, the one that carries the refused call's result. */
		@Volatile
		var secondTurnBody: String? = null

		override fun chat(turn: ChatTurn): String {
			if (turn.turnInCycle == 1) secondTurnBody = turn.requestBody
			val call =
				when (turn.turnInCycle) {
					0 -> {
						CorpusScript.call("set_route", "train" to "Train #999999", "target" to "nowhere")
					}

					1 -> {
						HOP.find(turn.cycleMessage)?.destructured?.let { (train, target) ->
							CorpusScript.call("set_route", "train" to train, "target" to target)
						}
					}

					else -> {
						null
					}
				}
			return call?.let { CorpusScript.toolCallReply(it, ids.incrementAndGet()) } ?: CorpusScript.DONE_REPLY
		}

		private companion object {
			val HOP = Regex("""- (Train #\d+) \(active\)[^\n]*?set_route target "([^"]+)"""")
		}
	}

	private companion object {
		private val sharedCycles = mutableMapOf<TrialNetwork, List<V2TrialCorpus.Cycle>>()

		/** Do not keep the rebuilt messages for the life of the test JVM. */
		@AfterAll
		@JvmStatic
		fun dropSharedCycles() = sharedCycles.clear()

		const val APPROVE_ROW = "(queued) -> needs approve_train only"

		/** An outcome line of an applied `set_route`: the train and the target of the call. */
		val APPLIED_SET_ROUTE = Regex("""(?m)^- set_route\((Train #@\d+), ([^,)]+)[^\n]*?\): applied""")

		/** A train row that offers a `set_route`: the train and the target. */
		val OFFER = Regex("""(?m)^- (Train #@\d+) \(active\)[^\n]*?set_route target "([^"]+)\"""")

		/** The L3-eligible cycles of the committed corpora (Issue #1631 ruling, 2026-12-19): re-pinned with the corpora of Issue #1833. */
		const val CU_L3_ELIGIBLE = 73
		const val PRAHA_L3_ELIGIBLE = 110

		/** Seed and step of the L2 messages (20 per corpus) that ask for no action (Issue #1828). */
		val CU_L2_NO_ACTION: List<Pair<Long, Long>> =
			listOf(0L to 98L, 0L to 255L, 1L to 29L, 1L to 232L)
		val PRAHA_L2_NO_ACTION: List<Pair<Long, Long>> =
			listOf(0L to 49L, 0L to 143L, 1L to 53L, 1L to 128L, 1L to 223L, 2L to 34L, 2L to 103L, 2L to 157L)
		val VYHYBNA_L2_NO_ACTION: List<Pair<Long, Long>> =
			listOf(0L to 57L, 0L to 92L, 0L to 195L, 0L to 243L, 0L to 250L)

		/**
		 * The tools with fewer than 20 states on vyhybna, in the seed-0 run: 15 `approve_train` states (Issue #1815)
		 * and 5 `release_hold` states.
		 */
		val VYHYBNA_NOT_APPLICABLE: List<String> = listOf("approve_train", "release_hold")
		const val VYHYBNA_CORPUS_SHA256 = "dbab7636fc7dc8c10e6471dc92c116e7a7afa1329f6b10cc6e49e060b2b6c443"
	}
}
