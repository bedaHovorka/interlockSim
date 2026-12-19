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
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThan
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Test
import java.security.MessageDigest

/**
 * The route block of the V1 STATION TOPOLOGY is the static part budget [PromptPart.ROUTES] of #1637 (Issue #1633,
 * ruling F1), no longer the code constant it was: 3,000 tokens on V1, carved out of `STATION_TOPOLOGY` so the V1
 * sum is unchanged; 0 on V2, which renders no route block. The lines are measured by the profile's calibrated count.
 */
class PromptRoutesPartTest : DispatcherKoinTestBase() {
	private fun prahaTopology(): StationTopology =
		loadNetworkContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_XML).use { context ->
			Station.from(context).applyBlockNames()
			StationTopologySerializer.describe(context)
		}

	private fun routeLinesIn(
		text: String,
		topology: StationTopology
	): Int =
		topology.routes
			.map { "\n  ${it.from}->${it.to}: " }
			.distinct()
			.sumOf { text.split(it).size - 1 }

	@Test
	fun `the V1 routes budget is 3000, carved out of STATION_TOPOLOGY so the V1 sum is unchanged`() {
		assertThat(PromptBudget.budgetOf(ToolSurface.V1, PromptPart.ROUTES)).isEqualTo(3_000)
		assertThat(PromptBudget.budgetOf(ToolSurface.V1, PromptPart.STATION_TOPOLOGY)).isEqualTo(2_600)
		assertThat(PromptBudget.totalOf(ToolSurface.V1)).isEqualTo(12_400L)
		assertThat(PromptPart.ROUTES.isStatic).isTrue()
		assertThat(PromptPart.ROUTES in PromptPart.CUT_PARTS, name = "ROUTES is not a counted cut part").isFalse()
	}

	@Test
	fun `V2 has a routes budget of 0 because its topology renders no route block`() {
		val topology = prahaTopology()
		assertThat(topology.routes.size, name = "Praha has routes").isGreaterThan(0)

		assertThat(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.ROUTES)).isEqualTo(0)
		assertThat(routeLinesIn(V2SystemPrompt.topologyText(topology), topology), name = "route lines in V2").isEqualTo(0)
	}

	@Test
	fun `the route block is measured by the calibrated count of the profile`() {
		val topology = prahaTopology()
		val atFactorOne = StationTopologySerializer.toPromptText(topology, promptBudget = PromptBudget(ToolSurface.V1))
		val atFactorTwo =
			StationTopologySerializer.toPromptText(topology, promptBudget = PromptBudget(ToolSurface.V1, tokenFactor = 2.0))

		assertThat(atFactorOne).isEqualTo(StationTopologySerializer.toPromptText(topology))
		assertThat(routeLinesIn(atFactorTwo, topology), name = "routes shown at factor 2")
			.isLessThan(routeLinesIn(atFactorOne, topology))
	}

	@Test
	fun `the default Praha topology is byte-equal to the one the code constant rendered`() {
		// Issue #1633: the SHA-256 of StationTopologySerializer.toPromptText(Praha) on the base 308d48fd, before the
		// route budget became PromptPart.ROUTES (the cut case: 216 routes, the closing line). Factor 1.0 changes nothing.
		val text = StationTopologySerializer.toPromptText(prahaTopology())
		val sha = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
		assertThat(sha).isEqualTo("6564600da699eca7e5c82133affb345a8e242b9af19ab10ad84e13e1d5c4e967")
	}

	@Test
	fun `the route lines shown stay within the ROUTES budget`() {
		val topology = prahaTopology()
		val budget = PromptBudget(ToolSurface.V1)
		val section = StationTopologySerializer.routeSection(topology.routes, budget)

		assertThat(section.closing.isNotEmpty(), name = "Praha's route block is cut").isTrue()
		assertThat(budget.tokensOf(section.lines) <= budget.budgetOf(PromptPart.ROUTES), name = "within budget").isTrue()
		assertThat(StationTopologySerializer.toPromptText(topology).contains(section.lines + section.closing)).isTrue()
	}
}
