/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidate
import kotlin.test.Test

/**
 * V2 `set_route` takes over the `TRAIN_DWELLING` verdict of `RouteRequestAdmission.admits` (Issue #1590 decision 6,
 * TSE review of #1674): a train in its planned dwell gets no route beyond its departure signal before the ready
 * second, the same as V1's `NextSectionTargets.refusal`. Pinned at O (the tool's pre-check) and at N (the routing
 * thread's translation of the same command on a later snapshot).
 *
 * Fixture: [TranslatorFixtures] with T1 standing at its departure signal S1; the one route S1→S3 crosses the
 * station track k3.
 */
class SetRouteDwellingPreCheckTest {
	private fun departureInput(dwelling: Boolean) =
		BlockInputObservation(
			blockId = "k-S1",
			towardSemaphoreName = "S1",
			state = TrackFacility.State.RESERVED,
			ownerTrainId = "T1",
			isApproachingThisInput = false,
			pathSetUpTowardThisInput = true,
			pathAlreadyExtendedBeyond = false,
			candidateTargets = listOf(semaphoreCandidate("S2", true), semaphoreCandidate("S3", true)),
			destinationName = "B",
			ownerAwaitsPlannedDeparture = dwelling,
			ownerReadySecond = if (dwelling) READY_SECOND else null
		)

	private fun snapshot(
		tick: Long,
		dwelling: Boolean
	): DispatchLoopSnapshot =
		TranslatorFixtures.snapshot(tick = tick).copy(innerBlockInputs = listOf(departureInput(dwelling)))

	@Test
	fun `a dwelling train's set_route from its departure signal is refused TRAIN_DWELLING at O and N`() {
		val command = HighLevelCommand.SetRoute("T1", "S3")

		val atO = CommandTranslator.preCheck(snapshot(O, dwelling = true), TranslatorFixtures.routeTable, command)
		assertThat(atO, name = "refusal at O").isNotNull()
		assertThat(atO!!.denial.code, name = "code at O").isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(atO.denial.stage, name = "stage at O").isEqualTo(DenialStage.PRE_CHECK)
		assertThat(atO.denial.detail, name = "detail at O").contains("until second 120")
		assertThat(atO.denial.alternatives, name = "alternatives at O").isEmpty()

		val atN =
			CommandTranslator.translate(
				snapshot(N, dwelling = true),
				TranslatorFixtures.routeTable,
				listOf(command),
				ActionAuthor.LLM,
				cycleId = 1L,
				observedTick = O
			)
		assertThat(atN.batch.commands, name = "commands at N").isEmpty()
		val refusal = atN.refusals.single()
		assertThat(refusal.denial.code, name = "code at N").isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(refusal.tick, name = "tick at N").isEqualTo(N)
	}

	@Test
	fun `the same set_route passes the pre-check once the dwell is over`() {
		val command = HighLevelCommand.SetRoute("T1", "S3")

		assertThat(CommandTranslator.preCheck(snapshot(O, dwelling = false), TranslatorFixtures.routeTable, command))
			.isNull()
	}

	private companion object {
		const val O = 4L
		const val N = 6L
		const val READY_SECOND = 120.0
	}
}
