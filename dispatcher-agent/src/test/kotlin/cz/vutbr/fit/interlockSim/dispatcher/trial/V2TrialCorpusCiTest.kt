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
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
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

	@Test
	fun `the corpus loads with 20 entries per V2 tool`() {
		assertThat(corpus.groupingBy { it.targetTool }.eachCount())
			.isEqualTo(V2TrialCorpus.TOOLS.associateWith { V2TrialCorpus.PER_TOOL })
		corpus.forEach {
			assertThat(it.scriptId).isEqualTo(CorpusScript.SCRIPT_ID)
			assertThat(it.seed).isEqualTo(V2TrialCorpus.SEED)
		}
	}

	@Test
	fun `every corpus message is rebuilt from its script step with the recorded hash`() {
		val cycles = V2TrialCorpus.rebuild { it.tracked() }.associateBy { it.tick }

		corpus.forEach { entry ->
			val cycle = cycles[entry.step]
			assertThat(cycle, name = "cycle of $entry").isNotNull()
			assertThat(V2TrialCorpus.sha256(cycle!!.canonicalMessage), name = "hash of $entry").isEqualTo(entry.messageSha256)
			assertThat(entry.targetTool in cycle.legalTools, name = "${entry.targetTool} legal at ${entry.step}").isTrue()
		}
	}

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

	/** A scripted model: a `set_route` of an unknown train, then the NEXT SECTION the message offers, then done. */
	private class RefusedThenNextSection : ModelBackend {
		private val ids = AtomicInteger()

		override fun chat(turn: ChatTurn): String {
			val call =
				when (turn.turnInCycle) {
					0 -> CorpusScript.call("set_route", "train" to "Train #999999", "target" to "nowhere")
					1 ->
						HOP.find(turn.cycleMessage)?.destructured?.let { (train, target) ->
							CorpusScript.call("set_route", "train" to train, "target" to target)
						}
					else -> null
				}
			return call?.let { CorpusScript.toolCallReply(it, ids.incrementAndGet()) } ?: CorpusScript.DONE_REPLY
		}

		private companion object {
			val HOP = Regex("""- (Train #\d+) \(active\)[^\n]*?set_route target "([^"]+)"""")
		}
	}
}
