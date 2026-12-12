/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * Issue #1581 (traffic-simulation-expert ruling): the translator judges each command of a batch on the snapshot
 * N, not on the batch's earlier commands. A `cancel_route` of the held train's conflicting route followed by its
 * `hold_train` in ONE batch therefore keeps the hold refused `HOLD_CONFLICTS_WITH_ROUTE` at N; the cancel still
 * translates. "Cancel in one cycle, hold in the next" is the legal order (ADR part 2 §2.3: the LLM cancels
 * first). Whether the owner wants the pair inside one batch is a question for the `hold_train` design of #1445.
 */
class CancelThenHoldOneBatchRefusedAtNTest {
	@Test
	fun `cancel then hold in one batch translates the cancel and refuses the hold at N`() {
		val heldTrainRoute = RouteReading("R5", "T1", "S1", "S3", listOf("y1"), entered = false)

		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(routes = listOf(TranslatorFixtures.r3, heldTrainRoute)),
				TranslatorFixtures.routeTable,
				listOf(
					HighLevelCommand.CancelRoute("R5"),
					HighLevelCommand.HoldTrain("T1", forTrain = "T3", clearOf = "B")
				),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.batch.commands)
			.containsExactly(LowLevelCommand.ReleaseRoute("R5", ActionAuthor.LLM, parentSeq = 0L))
		assertThat(translation.refusals.map { it.parentSeq to it.denial.code })
			.containsExactly(1L to DenialCode.HOLD_CONFLICTS_WITH_ROUTE)
	}
}
