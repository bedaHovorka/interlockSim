/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.endsWith
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import org.junit.jupiter.api.Test

/**
 * The V2 lines of the typed denial as the LLM reads it (Issue #1630): the `refused` flag of #1258 as three end words
 * of a `cancel_route` line, the facing-signal alternatives of #1402 on a `NO_ROUTE_EXISTS` refusal, the stale
 * SEMI_AUTO row and the operator reject (#1619). Every line stays within its ADR part 2 §2.3 cap.
 */
class TypedDenialV2LineTest {
	private fun releaseLine(
		end: AppliedOutcome.ReleaseEnd,
		denial: Denial? = null
	): String {
		val outcome =
			AppliedOutcome.CommandOutcome(
				CALL,
				applied = denial == null,
				denial = denial,
				deferred = end == AppliedOutcome.ReleaseEnd.DEFERRED,
				id = CommandId(1L),
				tickIndex = 1L,
				releaseEnd = end
			)
		return CommandOutcomeText.of(outcome)
	}

	@Test
	fun `a cancel_route line ends with released, deferred or refused`() {
		val refused =
			Denial.Plain(
				DenialCode.RELEASE_REFUSED,
				"Route release of 'Train #9999' refused: the route cannot be cut right after the block(s) the train " +
					"stands on (at W9999), so nothing was freed and no signal was reset; this clears only when the " +
					"train moves",
				conflictAt = ConflictElement(ConflictKind.SWITCH, "W9999")
			)

		assertThat(releaseLine(AppliedOutcome.ReleaseEnd.RELEASED)).isEqualTo("released.")
		assertThat(releaseLine(AppliedOutcome.ReleaseEnd.DEFERRED)).isEqualTo("deferred (signals reset, blocks kept).")
		val line = releaseLine(AppliedOutcome.ReleaseEnd.REFUSED, refused)
		assertThat(line).startsWith("REFUSED (RELEASE_REFUSED, WAIT) — ")
		assertThat(line).contains("W9999")
		assertThat(line).endsWith("refused (nothing changed).")
		assertThat(PromptTokenEstimate.of(line), name = "refusal body: $line")
			.isLessThanOrEqualTo(CommandOutcomeText.MAX_REFUSAL_TOKENS)
	}

	@Test
	fun `a NO_ROUTE_EXISTS refusal says no switch-legal route and names the facing signals`() {
		val denial =
			Denial.Plain(
				DenialCode.NO_ROUTE_EXISTS,
				"No path exists: S_60_20 → Kolin_2",
				alternatives = listOf("S_61_20", "S_62_20", "S_63_20", "S_64_20")
			)

		val line = CommandOutcomeText.refusal(denial)

		assertThat(line).contains("no switch-legal route")
		assertThat(line).contains("facing signal")
		assertThat(line).contains("S_61_20")
		assertThat(PromptTokenEstimate.of(line), name = line).isLessThanOrEqualTo(CommandOutcomeText.MAX_REFUSAL_TOKENS)
	}

	@Test
	fun `a stale SEMI_AUTO row reads as the STALE_SNAPSHOT outcome line`() {
		val outcome =
			AppliedOutcome.CommandOutcome(
				CALL,
				applied = false,
				denial = LowLevelDrain.staleDenial(1L, 9L),
				id = CommandId(1L),
				tickIndex = 1L
			)

		assertThat(CommandOutcomeText.of(outcome)).startsWith("REFUSED (STALE_SNAPSHOT, REPLAN) — ")
	}

	@Test
	fun `an operator reject reads as rejected by operator, not as a denial`() {
		val line = CommandOutcomeText.lineOf(AppliedOutcome.OperatorRejected(CALL, CommandId(1L), 1L))

		assertThat(line).isEqualTo("cancel_route(R9999): rejected by operator.")
	}

	private companion object {
		const val CALL = "cancel_route(R9999)"
	}
}
