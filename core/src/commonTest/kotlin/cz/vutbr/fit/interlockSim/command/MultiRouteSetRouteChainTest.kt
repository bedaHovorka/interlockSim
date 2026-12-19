/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * A multi-route `set_route` (Issue #1639; traffic-simulation-expert ruling 2026-12-12, railway-civil-engineer agrees):
 * a target that needs more than one route of a route-table chain becomes one parent with several `SetRoute`
 * children in travel order, each after the first linked to the route before it. In one drain the children commit in
 * travel order; at the first child refused at D the later children are not carried out (`NotCarried`, naming the
 * route before them), the earlier granted routes are kept, and the train stops at the end of the last granted route.
 *
 * Fixture ([TranslatorFixtures]): `T1` stands at `S1`; `B` is reached through `S2` (four first routes) or `S3`.
 */
class MultiRouteSetRouteChainTest {
	private fun translate(command: HighLevelCommand) =
		CommandTranslator.translate(
			TranslatorFixtures.snapshot(),
			TranslatorFixtures.routeTable,
			listOf(command),
			ActionAuthor.LLM,
			cycleId = 1L
		)

	@Test
	fun `a target two routes away becomes the chain's routes in travel order and each is linked to the one before`() {
		val commands = translate(HighLevelCommand.SetRoute("T1", "B", via = "K6")).batch.commands

		val routes = commands.map { it as LowLevelCommand.SetRoute }
		assertThat(routes.map { it.routeKey }).containsExactly("S1-S3", "S3-B")
		assertThat(routes.map { it.afterSetRouteOf }).containsExactly(null, "S1-S3")
		assertThat(routes.map { it.parentSeq }).containsExactly(0L, 0L)
	}

	@Test
	fun `several first routes to a chained target are refused AMBIGUOUS_TARGET with their aliases`() {
		val refusal = translate(HighLevelCommand.SetRoute("T1", "B")).refusals.single()

		assertThat(refusal.denial.code).isEqualTo(DenialCode.AMBIGUOUS_TARGET)
		assertThat(refusal.denial.alternatives).containsExactly("K2", "K3", "K4")
	}

	@Test
	fun `the chain through a chosen first route is planned when it is the only way on`() {
		val routes = translate(HighLevelCommand.SetRoute("T1", "B", via = "K3")).batch.commands

		assertThat(routes.map { (it as LowLevelCommand.SetRoute).routeKey }).containsExactly("S1-S2b", "S2-B")
	}

	@Test
	fun `a chain does not run on through an exit other than the target`() {
		// S1 -> C leaves the station by the exit C; C -> S9 enters it again. S9 lies behind that exit.
		val base = TranslatorFixtures.routeTable
		val leave = TranslatorFixtures.entry("S1", "C", "S1-C", listOf("z1"))
		val enter = TranslatorFixtures.entry("C", "S9", "C-S9", listOf("z2"))
		val table =
			RouteTable(
				routes =
					base.routes +
						mapOf(
							RoutePair("S1", "C") to RouteLookup.Found(listOf(leave)),
							RoutePair("C", "S9") to RouteLookup.Found(listOf(enter))
						),
				throughRoutes = base.throughRoutes + mapOf(RoutePair("A", "C") to RouteLookup.NoRoute)
			)

		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(),
				table,
				listOf(HighLevelCommand.SetRoute("T1", "S9")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.batch.commands, name = "no reversing chain").isEmpty()
		assertThat(
			translation.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.TARGET_NOT_NEXT_SECTION)
	}

	@Test
	fun `a refused middle child keeps the earlier route and does not carry out the later ones`() {
		val queue = LowLevelCommandQueue()
		val chain =
			listOf("S1-S2a" to null, "S2-S5" to "S1-S2a", "S5-B" to "S2-S5").map { (key, after) ->
				val (from, to) = key.split("-").let { it[0] to it[1] }
				LowLevelCommand.SetRoute(
					"T1",
					from,
					to,
					key,
					null,
					author = ActionAuthor.LLM,
					parentSeq = 0L,
					afterSetRouteOf = after
				)
			}
		queue.post(LowLevelBatch(1L, 3L, 3L, chain))
		val executed = mutableListOf<String?>()
		val commits =
			LowLevelDrain(queue, { command, _, _ ->
				val setRoute = command as LowLevelCommand.SetRoute
				executed += setRoute.routeKey
				if (setRoute.routeKey == "S2-S5") {
					CommitResult.RouteRequested(RouteRequestResult.Conflict("s5", "T2"))
				} else {
					CommitResult.RouteRequested(RouteRequestResult.Reserved("T1", 1))
				}
			}).drainAt(3L)

		assertThat(executed, name = "the later route never reaches the kernel").containsExactly("S1-S2a", "S2-S5")
		assertThat(commits[0].result).isInstanceOf(CommitResult.RouteRequested::class)
		val notCarried = commits[2].result as CommitResult.NotCarried
		assertThat(notCarried.denial.detail).isEqualTo("not set: the route before it, to S5, was not set")
	}
}
