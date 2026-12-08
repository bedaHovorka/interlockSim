/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): only a ReservePath counts a block transition.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import kotlin.test.Test

/**
 * ADR part 2 §2.4: the #456 discriminant of the inline rule-based arm moves into the low-level vocabulary
 * as [LowLevelCommand.SetRoute.countsBlockTransition], and only the translation of a
 * [HighLevelCommand.ReservePath] sets it. The effect at the drain (the #895 "Block transitions" column) is
 * pinned by the bracket, by `ControlArmGoldenOutcomeTest` and by `InlineCommitEffectsTest`.
 */
class ReservePathCountsBlockTransitionTest {
	@Test
	fun `only the translation of a ReservePath sets countsBlockTransition`() {
		val commands =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(),
					TranslatorFixtures.routeTable,
					listOf(
						HighLevelCommand.ReservePath("T1", "S1", "S3"),
						HighLevelCommand.SetRoute("T1", "S3"),
						HighLevelCommand.Reroute("T2", "B")
					),
					ActionAuthor.RULE_BASED,
					cycleId = 1L
				).batch.commands
				.filterIsInstance<LowLevelCommand.SetRoute>()

		assertThat(commands.map { it.countsBlockTransition }).containsExactly(true, false)
	}
}
