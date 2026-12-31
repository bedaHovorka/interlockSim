/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): V1 request_route passes its endpoints through.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationServiceTestBase
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.admitting
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import org.junit.jupiter.api.Test

/**
 * ADR part 2 §2.4 and §2.7, `RequestTrainRoute` (V1 only): the translator passes the caller's endpoints
 * through unchanged, reads no route table and no ranking, and raises no `AMBIGUOUS_TARGET`; at D the kernel
 * gets today's endpoint request with today's candidate selection. `ToolSurfaceVersionTest` (SP11) pins the
 * V1 schema bytes beside it.
 */
class V1RequestRouteEndpointTranslationTest : PathReservationServiceTestBase() {
	override fun loadTestContext(): DefaultSimulationContext =
		TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory)

	@Test
	fun aTargetTwoChainsReachRaisesNoAmbiguousTarget() {
		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.RequestRoute("T1", "S1", "S2")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands)
			.containsExactly(LowLevelCommand.RequestTrainRoute("T1", "S1", "S2", ActionAuthor.LLM, 0L))
	}

	@Test
	fun anOriginOtherThanTheLegalOriginPickIsPassedThroughNotReplaced() {
		// T1 stands at S1, so the V2 origin rule would pick S1; the V1 command names A.
		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.RequestRoute("T1", "A", "S2")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.batch.commands)
			.containsExactly(LowLevelCommand.RequestTrainRoute("T1", "A", "S2", ActionAuthor.LLM, 0L))
	}

	@Test
	fun theKernelGrantsTheSameBlocksAsTodaysEndpointRequest() {
		val commit =
			InlineCommandPipeline(
				RouteTable.EMPTY,
				NetworkCommandExecutor(
					DefaultNetworkActuatorPort(
						simulationContext,
						service
					),
					admitting()
				)
			).run(DispatchLoopSnapshot.EMPTY, listOf(HighLevelCommand.RequestRoute(TRAIN, "A", "s3")), ActionAuthor.LLM, 1L)
				.commits
				.single()

		val todayContext =
			TestFixtures.loadTwoSwitchLineSimulationContext(simulationContextFactory, editingContextFactory).tracked()
		val todayRegistry = todayContext.scope.get<PathReservationRegistry>()
		val today = DefaultNetworkActuatorPort(todayContext).requestRoute(TRAIN, "A", "s3")

		val result = (commit.result as CommitResult.RouteRequested).result
		assertThat(result).isInstanceOf<RouteRequestResult.Reserved>()
		assertThat(result).isEqualTo(today)
		assertThat(registry.heldBlockIds()).isEqualTo(todayRegistry.heldBlockIds())
	}

	private fun PathReservationRegistry.heldBlockIds(): List<String> =
		heldRoutes().flatMap { route -> route.blocks.map { BlockIdentity.stableBlockId(it) } }

	private companion object {
		const val TRAIN = "train1"
	}
}
