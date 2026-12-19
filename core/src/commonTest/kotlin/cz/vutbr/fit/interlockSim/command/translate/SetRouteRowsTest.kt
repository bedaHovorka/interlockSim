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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.CandidateTarget
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidate
import kotlin.test.Test

/**
 * The six `set_route` rows `SetRouteTranslation` gained in Issue #1588 (ADR part 2 §2.3), each at O (the tool's
 * pre-check on the cycle's snapshot, [CommandTranslator.preCheck]) and at N (the routing thread's translation of
 * the same command on a later snapshot, recorded with tick N): `ENDPOINT_IS_BLOCK_ID`,
 * `ROUTE_ALREADY_HELD_TO_SAME_TARGET`, `ROUTE_HELD_TO_DIFFERENT_TARGET`, `TARGET_NOT_TRAIN_DESTINATION`,
 * `TARGET_NOT_TOWARD_OWN_EXIT` and `HOLDING_FOR_OWN_EXIT`.
 *
 * Fixtures: [TranslatorFixtures] (T1 standing at S1, T2 at S2 holding the unentered route R1 S2→B, the queued
 * T4 at A) plus an exit `C` beside the train's own exit `B` on S2, and T5 standing at S2.
 */
class SetRouteRowsTest {
	private val s2ToC = RouteTableEntry("S2", "C", "S2-C", listOf("z1"), emptyList(), emptyList(), emptyList(), null)

	private val table: RouteTable =
		TranslatorFixtures.routeTable.let { base ->
			RouteTable(
				routes = base.routes + (RoutePair("S2", "C") to RouteLookup.Found(listOf(s2ToC))),
				throughRoutes = base.throughRoutes + (RoutePair("A", "C") to RouteLookup.NoRoute)
			)
		}

	private fun input(
		train: String,
		toward: String,
		candidates: List<CandidateTarget>,
		reachableVia: Set<String> = emptySet(),
		waitSeconds: Double? = null
	) = BlockInputObservation(
		blockId = "k-$toward",
		towardSemaphoreName = toward,
		state = TrackFacility.State.RESERVED,
		ownerTrainId = train,
		isApproachingThisInput = false,
		pathSetUpTowardThisInput = true,
		pathAlreadyExtendedBeyond = false,
		candidateTargets = candidates,
		destinationName = "B",
		destinationWaitSeconds = waitSeconds,
		destinationReachableVia = reachableVia
	)

	private fun snapshot(
		tick: Long,
		inputs: List<BlockInputObservation> = emptyList(),
		routes: List<RouteReading> = listOf(TranslatorFixtures.r1, TranslatorFixtures.r3)
	): DispatchLoopSnapshot {
		val base =
			TranslatorFixtures.snapshot(
				tick = tick,
				routes = routes,
				perceptions =
					listOf(
						TranslatorFixtures.perception("T1", "S1"),
						TranslatorFixtures.perception("T2", "S2"),
						TranslatorFixtures.perception("T5", "S2")
					)
			)
		return base.copy(innerBlockInputs = inputs)
	}

	/** The refusal of [command] at O (tick 4) and at N (tick 6), both of [expected]; returns the one at N. */
	private fun refusedAtOAndN(
		command: HighLevelCommand,
		expected: DenialCode,
		inputs: List<BlockInputObservation> = emptyList(),
		routes: List<RouteReading> = listOf(TranslatorFixtures.r1, TranslatorFixtures.r3)
	): TranslationRefusal {
		val atO = CommandTranslator.preCheck(snapshot(O, inputs, routes), table, command)
		assertThat(atO, name = "refusal at O").isNotNull()
		assertThat(atO!!.denial.code, name = "code at O").isEqualTo(expected)
		assertThat(atO.denial.stage, name = "stage at O").isEqualTo(DenialStage.PRE_CHECK)
		assertThat(atO.tick, name = "tick at O").isEqualTo(O)

		val atN =
			CommandTranslator.translate(
				snapshot(N, inputs, routes),
				table,
				listOf(command),
				ActionAuthor.LLM,
				cycleId = 1L,
				observedTick = O
			)
		assertThat(atN.batch.commands, name = "commands at N").isEmpty()
		val refusal = atN.refusals.single()
		assertThat(refusal.denial.code, name = "code at N").isEqualTo(expected)
		assertThat(refusal.tick, name = "tick at N").isEqualTo(N)
		return refusal
	}

	@Test
	fun `a track section as target is refused ENDPOINT_IS_BLOCK_ID at O and at N`() {
		refusedAtOAndN(HighLevelCommand.SetRoute("T1", "k3s"), DenialCode.ENDPOINT_IS_BLOCK_ID)
	}

	@Test
	fun `a target a live route of the train already ends at is refused ROUTE_ALREADY_HELD_TO_SAME_TARGET`() {
		val refusal = refusedAtOAndN(HighLevelCommand.SetRoute("T2", "B"), DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET)

		assertThat(refusal.denial.alternatives).containsExactly("R1")
	}

	@Test
	fun `a second route from the start signal of an unentered route is refused ROUTE_HELD_TO_DIFFERENT_TARGET`() {
		val held = RouteReading("R7", "T1", "S1", "S3", listOf("k3s"), entered = false)

		val refusal =
			refusedAtOAndN(
				HighLevelCommand.SetRoute("T1", "S2", via = "S1-S2a"),
				DenialCode.ROUTE_HELD_TO_DIFFERENT_TARGET,
				routes = listOf(TranslatorFixtures.r1, held)
			)

		assertThat(refusal.denial.alternatives).containsExactly("R7")
	}

	@Test
	fun `another exit the train's inputs do not list is refused TARGET_NOT_TRAIN_DESTINATION naming the own exit`() {
		val refusal = refusedAtOAndN(HighLevelCommand.SetRoute("T5", "C"), DenialCode.TARGET_NOT_TRAIN_DESTINATION)

		assertThat(refusal.denial.alternatives).containsExactly("B")
	}

	@Test
	fun `a signal away from the own exit is refused TARGET_NOT_TOWARD_OWN_EXIT naming the pick`() {
		val towardS2 =
			input(
				"T1",
				"S1",
				listOf(semaphoreCandidate("S2", true), semaphoreCandidate("S3", true)),
				reachableVia = setOf("S2")
			)

		val refusal =
			refusedAtOAndN(
				HighLevelCommand.SetRoute("T1", "k3"),
				DenialCode.TARGET_NOT_TOWARD_OWN_EXIT,
				inputs = listOf(towardS2)
			)

		assertThat(refusal.denial.alternatives).containsExactly("S2")
	}

	@Test
	fun `another exit of the own line is refused HOLDING_FOR_OWN_EXIT while the train waits for its own`() {
		val holding =
			input("T5", "S2", listOf(inOutCandidate("B", false), inOutCandidate("C", true)), waitSeconds = 0.0)

		val refusal =
			refusedAtOAndN(
				HighLevelCommand.SetRoute("T5", "C"),
				DenialCode.HOLDING_FOR_OWN_EXIT,
				inputs = listOf(holding)
			)

		assertThat(refusal.denial.alternatives).containsExactly("B")
	}

	@Test
	fun `the same exit is granted once the own-exit wait is over`() {
		val waitedOut =
			input("T5", "S2", listOf(inOutCandidate("B", false), inOutCandidate("C", true)), waitSeconds = null)

		assertThat(CommandTranslator.preCheck(snapshot(O, listOf(waitedOut)), table, HighLevelCommand.SetRoute("T5", "C")))
			.isNull()
	}

	private companion object {
		const val O = 4L
		const val N = 6L
	}
}
