/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.acceptance

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.messageContains
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.dispatcher.ToolMode
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptVariant
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The station axis of the acceptance grid (Issue #1737 PR 1): a cell is a profile, a tool mode and a station; the
 * station selects the corpus, the network of items 6 and 7 and the example of the wired grid. The `qwen2.5` cell
 * selects V2 by a recorded override, and each profile leaves the prompt reserve of 1,600 tokens.
 */
@DisplayName("#1737 - the acceptance grid has a station axis, a V2 override for qwen2.5 and a prompt reserve")
class AcceptanceStationAxisTest {
	private val inlined = ToolMode.INLINED_TOOL_CALLS

	private fun qwenRun(
		stations: List<String> = listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI),
		overrides: Map<String, ProfileOverride> = mapOf(QWEN to ProfileOverride(promptVariant = PromptVariant.V2))
	) = AcceptanceRunFile(listOf(QWEN), listOf(inlined), inlined, mapOf(QWEN to stations), overrides)

	private fun thinkingCapRun(overrides: Map<String, ProfileOverride> = mapOf(TC to ProfileOverride(numCtx = 20_480L))) =
		AcceptanceRunFile(
			listOf(TC),
			listOf(inlined),
			inlined,
			mapOf(TC to listOf(ExampleNames.PRAHA_HLAVNI_NADRAZI_AI)),
			overrides
		)

	@Test
	fun `a cell is profile times tool mode times station and its id and folder carry the station`() {
		val run = qwenRun().copy(toolModes = listOf(inlined, ToolMode.NATIVE_TOOL_RESULTS))

		assertThat(run.cells.map { it.id }).isEqualTo(
			listOf(
				"$QWEN/${inlined.name}/${ExampleNames.SHUNTING_LOOP_AI}",
				"$QWEN/${inlined.name}/${ExampleNames.CERVENY_UJEZD_AI}",
				"$QWEN/${ToolMode.NATIVE_TOOL_RESULTS.name}/${ExampleNames.SHUNTING_LOOP_AI}",
				"$QWEN/${ToolMode.NATIVE_TOOL_RESULTS.name}/${ExampleNames.CERVENY_UJEZD_AI}"
			)
		)
		assertThat(run.cellsOf(CellScope.BASE).map { it.station })
			.isEqualTo(listOf(ExampleNames.SHUNTING_LOOP_AI, ExampleNames.CERVENY_UJEZD_AI))
		assertThat(run.cells.first().relativeFolder).isEqualTo("${inlined.name}/${ExampleNames.SHUNTING_LOOP_AI}")
	}

	@Test
	fun `the qwen2_5 cell selects V2 by a recorded override and without it the run file is refused`() {
		val run = qwenRun()
		run.check()

		val cell = run.cells.first()
		assertThat(cell.profile().promptVariant).isEqualTo(PromptVariant.V2)
		assertThat(cell.profile().overrides).isEqualTo(listOf("promptVariant"))
		assertThat(cell.profileOverrides).isEqualTo(listOf("promptVariant"))
		assertFailure { qwenRun(overrides = emptyMap()).check() }.messageContains("V2 only")
	}

	@Test
	fun `a prompt variant override is refused off the default profile`() {
		assertFailure { thinkingCapRun(mapOf(TC to ProfileOverride(PromptVariant.V2, 20_480L))).check() }
			.messageContains("default profile")
	}

	@Test
	fun `the prompt reserve is 1600 tokens - ThinkingCap has 92 and needs num_ctx 20480, qwen2_5 has room`() {
		val profiles = cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles.shipped
		val tc = checkNotNull(profiles.byId(TC))
		val qwen = checkNotNull(profiles.byId(QWEN))

		assertThat(PromptReserve.freeRoom(tc)).isEqualTo(92L)
		assertThat(PromptReserve.numCtxFor(tc)).isEqualTo(20_480L)
		assertThat(PromptReserve.freeRoom(qwen)).isEqualTo(8_284L)
		assertThat(PromptReserve.numCtxFor(qwen)).isEqualTo(qwen.numCtx)
	}

	@Test
	fun `a profile whose cell leaves less than the reserve is refused and the override that gives it is accepted`() {
		val run = thinkingCapRun()
		run.check()
		val cell = run.cells.single()
		assertThat(cell.profile().numCtx).isEqualTo(20_480L)
		assertThat(cell.profileOverrides).isEqualTo(listOf("numCtx"))

		assertFailure { thinkingCapRun(emptyMap()).check() }.messageContains("prompt reserve")
		assertFailure { thinkingCapRun(mapOf(TC to ProfileOverride(numCtx = 17_000L))).check() }
			.messageContains("prompt reserve")
	}

	@Test
	fun `every profile needs a station and each station needs a corpus`() {
		assertFailure { qwenRun(stations = emptyList()).check() }.messageContains("names no station")
		assertFailure { qwenRun(stations = listOf("noSuchExample")).check() }.messageContains("No corpus for 'noSuchExample'")
	}

	@Test
	fun `a V2 tool that no station of a profile gives 20 states is refused - it is judged on at least one station`() {
		val vyhybnaOnly = qwenRun(stations = listOf(ExampleNames.SHUNTING_LOOP_AI))

		assertFailure { vyhybnaOnly.check() }.messageContains("[approve_train, release_hold]")
		vyhybnaOnly.copy(tools = vyhybnaOnly.tools - "approve_train" - "release_hold").check()
		qwenRun().check()
	}

	@Test
	fun `L1 of a tool with fewer than 20 states on the station is not applicable there - never silently dropped`() {
		val line =
			AcceptanceRules.l1(
				"c",
				ExampleNames.SHUNTING_LOOP_AI,
				"release_hold",
				emptyList(),
				void = false,
				planned = 20,
				available = 6
			)

		assertThat(line.verdict).isEqualTo(Verdict.NOT_APPLICABLE)
		assertThat(line.figure).startsWith("6 target states")
		assertThat(
			AcceptanceRules
				.l1("c", "x", "set_route", emptyList(), void = false, planned = 20, available = 20)
				.verdict
		).isEqualTo(Verdict.NOT_MEASURED)
	}

	@Test
	fun `the wired grid names the run file's history length, none by default`() {
		val shipped = qwenRun()
		val written = AcceptanceRunFile.json.encodeToString(AcceptanceRunFile.serializer(), shipped.copy(historyN = 3))
		val named = AcceptanceRunFile.parse(written)

		assertThat(WiredRuns.gridOf(shipped, shipped.cells.first()).axes.historyN).isEqualTo(listOf(0))
		assertThat(WiredRuns.gridOf(named, named.cells.first()).axes.historyN).isEqualTo(listOf(3))
		assertFailure { shipped.copy(historyN = -1).check() }
			.isInstanceOf(IllegalArgumentException::class)
			.messageContains("historyN")
	}

	@Test
	fun `the wired grid of a cell runs the station's example with the station's traffic seeds and the cell's variant`() {
		val run =
			qwenRun().copy(
				trafficSeeds = listOf(0L),
				trafficSeedsByStation =
					mapOf(ExampleNames.CERVENY_UJEZD_AI to listOf(5L, 6L))
			)

		val vyhybna = WiredRuns.gridOf(run, run.cells.first { it.station == ExampleNames.SHUNTING_LOOP_AI }).axes
		val cerveny = WiredRuns.gridOf(run, run.cells.first { it.station == ExampleNames.CERVENY_UJEZD_AI }).axes

		assertThat(vyhybna.example).isEqualTo(listOf(ExampleNames.SHUNTING_LOOP_AI))
		assertThat(vyhybna.trafficSeed).isEqualTo(listOf(0L))
		assertThat(cerveny.example).isEqualTo(listOf(ExampleNames.CERVENY_UJEZD_AI))
		assertThat(cerveny.trafficSeed).isEqualTo(listOf(5L, 6L))
		assertThat(cerveny.promptVariant).isEqualTo(listOf("V2"))
		assertThat(thinkingCapRun().let { WiredRuns.gridOf(it, it.cells.single()).axes.promptVariant }).isEqualTo(listOf(""))
		assertThat(
			run.cells
				.first()
				.profile()
				.overrides
		).doesNotContain("numCtx")
	}

	private companion object {
		const val QWEN = "qwen25-7b-instruct"
		const val TC = "thinkingcap-qwen-dispatcher"
	}
}
