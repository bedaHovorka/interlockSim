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
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.CancelRouteByIdTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.RenewRouteTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.SetRouteTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadShuntingLoopContext
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The V2 prompt variant, the minimum (Issue #1588; agent-architect, 2026-12-08): on V2 no prompt, cycle line or
 * tool result names `request_route` or a `from` argument; the NEXT SECTION is offered as a `set_route` target; each
 * tool call gets one outcome line headed by the V2 tool name and the model's own arguments, and a granted
 * `set_route` line carries its route id.
 */
class V2PromptTest : DispatcherKoinTestBase() {
	private fun assertNoV1Vocabulary(
		text: String,
		what: String
	) {
		assertThat(text, name = what).doesNotContain("request_route")
		assertThat(text, name = what).doesNotContain("fromEndpointName")
		assertThat(Regex("""\bfrom\s*[=:(]""").containsMatchIn(text), name = "$what names a from argument").isFalse()
	}

	@Test
	fun `the V2 system prompt and topology name no V1 tool, no from argument and no menu`() {
		val prompt = KoogAgentFactory.buildSystemPrompt(3, PromptVariant.V2, 2)
		val topology = loadShuntingLoopContext().use { V2SystemPrompt.topologyText(StationTopologySerializer.describe(it)) }

		assertThat(prompt).isEqualTo(V2SystemPrompt.build(3, 2))
		listOf(
			"set_route",
			"cancel_route",
			"renew_route",
			"approve_train",
			"no_op"
		).forEach { assertThat(prompt).contains(it) }
		assertNoV1Vocabulary(prompt, "system prompt")
		assertNoV1Vocabulary(topology, "topology")
		assertThat(Regex("""(?m)^\s*\d+[.)]\s""").containsMatchIn(prompt + topology), name = "numbered lines").isFalse()
	}

	@Test
	fun `the system prompt of V2_REAL_CALLS is byte-equal to V2's and the variant parses`() {
		assertThat(KoogAgentFactory.buildSystemPrompt(3, PromptVariant.V2_REAL_CALLS, 2))
			.isEqualTo(KoogAgentFactory.buildSystemPrompt(3, PromptVariant.V2, 2))
		assertThat(PromptVariant.parse(" v2_real_calls ")).isEqualTo(PromptVariant.V2_REAL_CALLS)
	}

	@Test
	fun `the V2 prompt does not claim a refused reroute changed nothing`() {
		val prompt = V2SystemPrompt.build(3, 2)

		assertThat(prompt).doesNotContain("A REFUSED call changed nothing and needs no cancel_route.")
		assertThat(prompt).contains(
			"A REFUSED call changed nothing unless its line says 'still changed'; then it needs no cancel_route for " +
				"what it did not set."
		)
	}

	@Test
	fun `the V2 topology lists the station tracks as set_route targets and not as track sections`() {
		lateinit var tracks: List<String>
		val topology =
			loadShuntingLoopContext().use { context ->
				tracks = V2SystemPrompt.stationTrackNames(buildRouteTable(context))
				V2SystemPrompt.topologyText(StationTopologySerializer.describe(context), tracks)
			}
		val stationLine = topology.lines().single { it.startsWith("  Station tracks: ") }
		val sectionLine = topology.lines().single { it.startsWith("Track sections (never a set_route target): ") }

		assertThat(tracks, name = "station tracks of the shunting loop").isNotEmpty()
		assertThat(stationLine).isEqualTo("  Station tracks: " + tracks.joinToString(", ") { "\"$it\"" })
		tracks.forEach { assertThat(sectionLine).doesNotContain("\"$it\"") }
	}

	@Test
	fun `the NEXT SECTION is offered as a set_route target with no origin`() {
		val clause = V2SystemPrompt.nextHopClause(NextHopOutcome.Hop("S1", "S2"))

		assertThat(clause).contains("set_route target \"S2\"")
		assertThat(clause).doesNotContain("S1")
		listOf(
			NextHopOutcome.RouteAlreadySet,
			NextHopOutcome.NoSectionReservable,
			NextHopOutcome.ClaimedByAnotherTrain("S3")
		).forEach { assertNoV1Vocabulary(V2SystemPrompt.nextHopClause(it), it.toString()) }
	}

	/**
	 * Ruling D2 on #1639 (traffic-simulation-expert, 2026-12-16): where more than one route reaches the target, the
	 * NEXT SECTION line names the key alias of the resolver's route as `via`, so the offered call passes the
	 * pre-check; with no `via` the line is the one above, byte for byte.
	 */
	@Test
	fun `a NEXT SECTION with more than one route there names the resolver's route as via`() {
		assertThat(V2SystemPrompt.nextHopClause(NextHopOutcome.Hop("S1", "S14"), via = "K79"))
			.isEqualTo("NEXT SECTION: set_route target \"S14\" via \"K79\" — the one route that helps this train now.")
		assertThat(V2SystemPrompt.nextHopClause(NextHopOutcome.Hop("S1", "S14")))
			.isEqualTo("NEXT SECTION: set_route target \"S14\" — the one route that helps this train now.")
	}

	@Test
	fun `the V2 tool results name no V1 tool and no from argument`() {
		val inputs = V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY })
		val holder = SinkHolder()
		val results =
			runBlocking {
				listOf(
					SetRouteTool(holder, inputs).execute(mapOf("train" to "T1", "target" to "S2")),
					CancelRouteByIdTool(holder, inputs).execute(mapOf("route" to "R1")),
					RenewRouteTool(holder, inputs).execute(mapOf("route" to "R1")),
					SetRouteTool(holder, inputs).execute(emptyMap())
				)
			}

		results.forEach { assertNoV1Vocabulary(it.toString(), it.toString()) }
		assertNoV1Vocabulary(CommandOutcomeText.refusal(Denial.Plain(DenialCode.NO_ROUTE_HELD, "x", listOf("R1"))), "line")
	}

	@Test
	fun `each call gets one outcome line headed by its V2 tool name and the model's own arguments`() {
		fun line(
			command: HighLevelCommand,
			denial: Denial? = null,
			routeId: String? = null,
			deferred: Boolean = false
		): String {
			val outcome =
				AppliedOutcome.CommandOutcome(
					checkNotNull(CommandOutcomeText.callOf(command)),
					denial == null,
					denial,
					routeId,
					deferred,
					CommandId(1L),
					1L
				)
			return "${outcome.call}: ${CommandOutcomeText.of(outcome)}"
		}

		assertThat(line(HighLevelCommand.SetRoute("Train 5", "k5", "S3-k5b"), routeId = "R17"))
			.isEqualTo("set_route(Train 5, k5, via S3-k5b): applied — route R17.")
		assertThat(line(HighLevelCommand.CancelRoute("R3"), deferred = true))
			.isEqualTo("cancel_route(R3): deferred (signals reset, blocks kept).")
		assertThat(
			line(HighLevelCommand.RenewRoute("R4"), Denial.Plain(DenialCode.NO_ROUTE_HELD, "No live route has the id 'R4'"))
		).isEqualTo("renew_route(R4): REFUSED (NO_ROUTE_HELD, REPLAN) — No live route has the id 'R4'")
	}
}
