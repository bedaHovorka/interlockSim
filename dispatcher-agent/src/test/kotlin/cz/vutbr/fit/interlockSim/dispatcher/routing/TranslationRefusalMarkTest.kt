/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1572, ruling R37 Q3): an action outcome says whether its refusal was decided at translation.
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.DirectDecisionHandOff
import cz.vutbr.fit.interlockSim.dispatcher.DispatchDecisionApplier
import cz.vutbr.fit.interlockSim.dispatcher.HoldCommandFixture
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcome
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.dispatcher.planner.RefusalPoint
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import io.mockk.mockk
import org.junit.jupiter.api.Test

/**
 * The run JSON counts the refusals decided at translation (N) by code and by author (Issue #1572, ruling R37 Q3), so
 * the applier marks their action outcomes [RefusalPoint.TRANSLATION]: a refusal the routing thread recorded in the
 * ledger, and a refusal of the inline translator. A refusal decided at the drain (D), such as `STALE_SNAPSHOT`, is not
 * one. A translation refusal with a PRE_CHECK code is [ActionPhase.REJECTED_BY_VALIDATOR], as the outcome's stage
 * invariant requires.
 */
class TranslationRefusalMarkTest {
	@Test
	fun `a routed refusal at translation is marked, a stale refusal at the drain is not`() {
		val fixture = RoutedDrainFixture()
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = mockk(relaxed = true),
				onApproveTrain = admitting(),
				actionOutcomeSink = { fixture.actionOutcomes += it },
				snapshotSource = fixture::published,
				routed = fixture.pipeline,
				routeTable = RouteTable.EMPTY
			)
		fixture.pipeline.ledger.refuse(
			fixture.parent(HighLevelCommand.ApproveTrain("T1")),
			Denial.Plain(DenialCode.DROPPED_INVALID, "ApproveTrain has no command form"),
			cycleId = 7L
		)
		val admit = LowLevelCommand.AdmitTrain("T2", ActionAuthor.LLM, 0L)
		fixture.post(admit to fixture.parent(HighLevelCommand.ApproveTrain("T2")))

		fixture.drain(applier, steps = 3)

		assertThat(fixture.actionOutcomes.map { it.denial?.code to it.refusedAt }, name = "outcomes")
			.containsExactly(
				DenialCode.DROPPED_INVALID to RefusalPoint.TRANSLATION,
				DenialCode.STALE_SNAPSHOT to null
			)
		// Issue #1572 (R37 Q4): the drain notes the cycle of a refusal at translation for the cycle counters.
		assertThat(fixture.pipeline.stamps.refusedAtTranslation(), name = "cycles refused at translation")
			.isEqualTo(setOf(7L))
	}

	@Test
	fun `an inline hold refused by the translator is marked and reported with its PRE_CHECK phase`() {
		val outcomes = mutableListOf<ActionOutcome>()
		val published = HoldCommandFixture.snapshot("T1")
		val heldTrainRoute = RouteReading("R5", "T1", "S1", "S3", listOf("y1"), entered = false)
		val snapshot =
			published.copy(snapshot = published.snapshot.copy(routes = published.snapshot.routes + heldTrainRoute))
		val applier =
			DispatchDecisionApplier(
				queue = DirectDecisionHandOff(),
				networkActuator = mockk(relaxed = true),
				onApproveTrain = admitting(),
				actionOutcomeSink = { outcomes += it },
				routeTable = HoldCommandFixture.routeTable(),
				snapshotSource = { snapshot }
			)

		applier.applyCommands(listOf(HoldCommandFixture.command("T1")), ActionAuthor.LLM, "", 1L)

		assertThat(outcomes.map { Triple(it.phase, it.denial?.code, it.refusedAt) }, name = "outcomes")
			.containsExactly(
				Triple(ActionPhase.REJECTED_BY_VALIDATOR, DenialCode.HOLD_CONFLICTS_WITH_ROUTE, RefusalPoint.TRANSLATION)
			)
	}
}
