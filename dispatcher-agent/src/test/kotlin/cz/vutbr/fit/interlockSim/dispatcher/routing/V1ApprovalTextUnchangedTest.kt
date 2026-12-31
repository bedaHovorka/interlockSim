/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.TimeUnit

/**
 * The V1 cycle message of an approval is frozen (owner ruling on Issue #1923): a useless repeat still reads "applied."
 * below the capacity and "at capacity" at a full station, although the outcome is a refusal now. The expected texts
 * were recorded on the code before #1923. A change of a text here changes the input of the V1 model: it needs the owner.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class V1ApprovalTextUnchangedTest : DispatcherKoinTestBase() {
	private fun run(
		path: ApprovalPath,
		liveCount: Boolean = true
	) = ApprovalScriptRun(TestFixtures.newShuntingSimulationContext().tracked(), path, SCRIPT, liveCount).run()

	private fun ApprovalScriptRun.outcomeLines(): List<List<String>> =
		SCRIPT.indices.map { step -> v1Message(step).lines().filter { it.startsWith("- approve_train") } }

	@ParameterizedTest
	@EnumSource(value = ApprovalPath::class, names = ["INLINE", "ROUTED_V1"])
	fun `every approval line reads as before`(path: ApprovalPath) {
		assertThat(run(path).outcomeLines()).isEqualTo(
			listOf(
				listOf(applied('A'), applied('A')),
				listOf(applied('A'), applied('X')),
				listOf(applied('B')),
				listOf(atCapacity('A'), atCapacity('X'), atCapacity('C'))
			)
		)
	}

	@ParameterizedTest
	@EnumSource(value = ApprovalPath::class, names = ["INLINE", "ROUTED_V1"])
	fun `without a live count every approval line reads applied, as before`(path: ApprovalPath) {
		assertThat(run(path, liveCount = false).outcomeLines())
			.isEqualTo(SCRIPT.map { step -> step.map(::applied) })
	}

	@Test
	fun `the whole V1 message after a repeat at a full station reads as before`() {
		assertThat(run(ApprovalPath.ROUTED_V1).v1Message(step = 3, queued = "AC")).isEqualTo(WHOLE_MESSAGE)
	}

	private fun applied(train: Char) = "- approve_train for \"$train\": applied."

	private fun atCapacity(train: Char) = "- approve_train for \"$train\": REFUSED — station is at capacity."

	private companion object {
		/** Two repeats in one drain and across drains, an unknown train; then the same at a full station. */
		val SCRIPT = listOf("AA", "AX", "B", "AXC")

		val WHOLE_MESSAGE =
			listOf(
				"OUTCOMES OF YOUR PREVIOUS ACTIONS (since your last cycle):",
				"- approve_train for \"A\": REFUSED — station is at capacity.",
				"- approve_train for \"X\": REFUSED — station is at capacity.",
				"- approve_train for \"C\": REFUSED — station is at capacity.",
				"Dispatch cycle at simTime=0.0.",
				"Active (approved) trains right now: 0 / 2",
				"Queued (unapproved) trains: 2",
				"- A (queued) -> needs approve_train only — its first route is offered on a later cycle, once it is running.",
				"- C (queued) -> needs approve_train only — its first route is offered on a later cycle, once it is running.",
				"The two lists above are the complete set of trains you may name this cycle; pass a trainId/trainName " +
					"exactly as written there, never one you inferred. Switch and signal aspects change as a side effect " +
					"of requesting and canceling routes — there is no tool to set them directly.",
				"Reminder: a granted route reservation alone does not move a train — call approve_train(trainId) for " +
					"each queued train above once you want it to depart.",
				"When your actions for this tick are done, finish with one short plain-text sentence and no further " +
					"tool calls.",
				""
			).joinToString("\n")
	}
}
