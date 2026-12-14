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
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.command.translate.TranslatorFixtures
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * A multi-route `set_route` for a train whose planned stop is still pending (#1678 chain ruling of the
 * traffic-simulation-expert, 2026-12-15): the chain ends at the first route that crosses a station track. A chain with
 * a route after that one would set the departure route together with the entry route (a through route for a stopping
 * train), so it is refused `TRAIN_DWELLING` with the end of the station-track route as the alternative.
 *
 * Fixture: the route table `A -> S1 -> S3 (station track k3) -> B` only, so every chain is unique; `T4` waits queued
 * at `A`, `T5` runs towards `S3` on its entered route `R5` (`A -> S1`).
 */
class MultiRouteSetRouteChainPlannedStopTest {
	private val table =
		RouteTable(
			routes =
				mapOf(
					RoutePair("A", "S1") to RouteLookup.Found(listOf(TranslatorFixtures.aToS1)),
					RoutePair("S1", "S3") to RouteLookup.Found(listOf(TranslatorFixtures.s1ToS3)),
					RoutePair("S3", "B") to RouteLookup.Found(listOf(TranslatorFixtures.s3ToB))
				),
			throughRoutes = TranslatorFixtures.routeTable.throughRoutes
		)

	private fun snapshot(pending: List<String>): DispatchLoopSnapshot =
		TranslatorFixtures.snapshot(
			routes = listOf(RouteReading("R5", "T5", "A", "S1", listOf("e1"), entered = true)),
			perceptions = listOf(TranslatorFixtures.perception("T5", "S3", velocity = 5.0)),
			plannedStopPendingTrains = pending
		)

	private fun translate(
		command: HighLevelCommand,
		snapshot: DispatchLoopSnapshot,
		routeTable: RouteTable = table
	) = CommandTranslator.translate(snapshot, routeTable, listOf(command), ActionAuthor.LLM, cycleId = 1L)

	@Test
	fun `a queued train with a pending planned stop is refused TRAIN_DWELLING for a chain beyond the station track`() {
		val translation = translate(HighLevelCommand.SetRoute("T4", "B"), snapshot(pending = listOf("T4", "T5")))

		assertThat(translation.batch.commands, name = "commands").isEmpty()
		val denial = translation.refusals.single().denial
		assertThat(denial.code).isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(denial.detail).isEqualTo("stops on k3 first; set the route to S3")
		assertThat(denial.alternatives).containsExactly("S3")
	}

	@Test
	fun `a moving train with a pending planned stop is refused the same way`() {
		val translation = translate(HighLevelCommand.SetRoute("T5", "B"), snapshot(pending = listOf("T5")))

		assertThat(translation.batch.commands, name = "commands").isEmpty()
		val denial = translation.refusals.single().denial
		assertThat(denial.code).isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(denial.alternatives).containsExactly("S3")
	}

	@Test
	fun `a chain that ends at the station track is planned for a pending train`() {
		val commands = translate(HighLevelCommand.SetRoute("T4", "S3"), snapshot(pending = listOf("T4"))).batch.commands

		assertThat(commands.map { (it as LowLevelCommand.SetRoute).routeKey }).containsExactly("A-S1", "S1-S3")
	}

	@Test
	fun `a train without a pending stop keeps the full chain`() {
		val commands =
			translate(
				HighLevelCommand.SetRoute("T1", "B", via = "K6"),
				TranslatorFixtures.snapshot(plannedStopPendingTrains = listOf("T4")),
				TranslatorFixtures.routeTable
			).batch.commands

		val routes = commands.map { it as LowLevelCommand.SetRoute }
		assertThat(routes.map { it.routeKey }).containsExactly("S1-S3", "S3-B")
		assertThat(routes.map { it.afterSetRouteOf }).containsExactly(null, "S1-S3")
	}
}
