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
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The train ordinals of a trial run have a fixed base (Issue #1630 review): the run names its first train
 * `Train #1`, and a train name the model makes up (a hallucinated `Train #0` in its arguments or a tool result) never
 * moves the base, so a valid argument read after it still replays against the same train.
 */
@DisplayName("A trial run's train ordinals start at Train #1 and do not move on model text (Issue #1630)")
class CanonicalTrainNamesTest : DispatcherKoinTestBase() {
	@Test
	fun `a hallucinated Train #0 before a valid Train #1 keeps the valid name's ordinal`() {
		val names = CanonicalTrainNames()

		names.canonical("""set_route(Train #0, "nowhere")""")
		val valid = names.canonical("Train #1")

		assertThat(valid).isEqualTo("Train #@1")
		assertThat(names.real(valid)).isEqualTo("Train #1")
		assertThat(names.real("Train #@2")).isEqualTo("Train #2")
	}

	@Test
	fun `a trial run names its first train Train #1`() {
		var first: String? = null
		lateinit var run: V2TrialRun
		val script = lazy { CorpusScript(run) }
		run =
			V2TrialRun(
				END_TIME_SECONDS,
				object : ModelBackend {
					override fun chat(turn: ChatTurn): String = script.value.chat(turn)
				},
				track = { it.tracked() }
			)
		run.onCycle = { _, message -> if (first == null) first = TRAIN.find(message)?.value }

		assertThat(run.start(), name = "run failure").isNull()
		assertThat(first, name = "the first train a cycle message names").isEqualTo("Train #1")
	}

	private companion object {
		const val END_TIME_SECONDS = 10L
		val TRAIN = Regex("""Train #\d+""")
	}
}
