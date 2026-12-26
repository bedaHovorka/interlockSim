/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): set_route with and without `via`.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.SwitchSetting
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import kotlin.test.Test

/**
 * `S1 -> S2` has four routes in search order `d, b, a, c`. Without `via` the target is ambiguous: the
 * refusal is `AMBIGUOUS_TARGET`, a pre-check, with at most three key aliases in key order, raised at O
 * (the tool's pre-check) and again at N (the translation), each stamped with its own snapshot tick.
 * With `via` the named route is planned, never another one, and never by cost.
 *
 * `via` and the alternatives speak the station-wide key alias (ADR part 2 §2.3 ruling, Issue #1639): `K` + the
 * 1-based index of the key in `String` order of the table's distinct route keys. In the fixture table
 * `A-S1` is K1, `S1-S2a`..`S1-S2d` are K2..K5, `S1-S3` K6, `S2-B` K7, `S3-B` K8. The translated
 * [LowLevelCommand.SetRoute] keeps the full key; a full key given as `via` is refused.
 */
class SetRouteViaTest {
	private val ambiguous = HighLevelCommand.SetRoute("T1", "S2")

	@Test
	fun `a target two routes reach is refused AMBIGUOUS_TARGET with three keys in key order at O`() {
		val refusal =
			CommandTranslator.preCheck(TranslatorFixtures.snapshot(tick = 4L), TranslatorFixtures.routeTable, ambiguous)

		assertThat(refusal).isNotNull()
		assertThat(refusal!!.tick).isEqualTo(4L)
		assertThat(refusal.denial.code).isEqualTo(DenialCode.AMBIGUOUS_TARGET)
		assertThat(refusal.denial.stage).isEqualTo(DenialStage.PRE_CHECK)
		assertThat(refusal.denial.alternatives).containsExactly("K2", "K3", "K4")
	}

	@Test
	fun `the same target is refused again at N and recorded with tick N`() {
		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(tick = 6L),
				TranslatorFixtures.routeTable,
				listOf(ambiguous),
				ActionAuthor.LLM,
				cycleId = 2L,
				observedTick = 4L
			)

		assertThat(translation.batch.commands).isEmpty()
		val refusal = translation.refusals.single()
		assertThat(refusal.tick).isEqualTo(6L)
		assertThat(refusal.denial.code).isEqualTo(DenialCode.AMBIGUOUS_TARGET)
		assertThat(refusal.denial.alternatives).containsExactly("K2", "K3", "K4")
	}

	@Test
	fun `via selects its route and its switch positions`() {
		val command =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(),
					TranslatorFixtures.routeTable,
					listOf(HighLevelCommand.SetRoute("T1", "S2", via = "K3")),
					ActionAuthor.LLM,
					cycleId = 1L
				).batch.commands
				.single() as LowLevelCommand.SetRoute

		assertThat(command.routeKey).isEqualTo("S1-S2b")
		assertThat(command.precondition!!.sectionIds).containsExactly("b1", "b2")
		assertThat(command.precondition.switchSettings)
			.containsExactly(SwitchSetting("v1", RailSwitch.Conf.BRANCH))
	}

	@Test
	fun `a via that names no route to the target is refused UNKNOWN_ENDPOINT listing the aliases`() {
		val refusal =
			CommandTranslator.preCheck(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				HighLevelCommand.SetRoute("T1", "S2", via = "K6")
			)

		assertThat(refusal!!.denial.code).isEqualTo(DenialCode.UNKNOWN_ENDPOINT)
		assertThat(refusal.denial.alternatives).containsExactly("K2", "K3", "K4")
	}

	@Test
	fun `a full route key given as via is refused UNKNOWN_ENDPOINT with the alias alternatives`() {
		val refusal =
			CommandTranslator.preCheck(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				HighLevelCommand.SetRoute("T1", "S2", via = "S1-S2b")
			)

		assertThat(refusal!!.denial.code).isEqualTo(DenialCode.UNKNOWN_ENDPOINT)
		assertThat(refusal.denial.alternatives).containsExactly("K2", "K3", "K4")
		assertThat(refusal.denial.detail).isEqualTo("via takes a key alias")
	}

	@Test
	fun `an alias this station does not have is refused as an unknown key alias`() {
		val refusal =
			CommandTranslator.preCheck(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				HighLevelCommand.SetRoute("T1", "S2", via = "K99999")
			)

		assertThat(refusal!!.denial.code).isEqualTo(DenialCode.UNKNOWN_ENDPOINT)
		assertThat(refusal.denial.detail).isEqualTo("unknown key alias")
		assertThat(refusal.denial.alternatives).containsExactly("K2", "K3", "K4")
	}

	@Test
	fun `the key aliases follow the String order of the distinct route keys`() {
		val table = TranslatorFixtures.routeTable

		assertThat(table.keyAliases.toList()).containsExactly(
			"A-S1" to "K1",
			"S1-S2a" to "K2",
			"S1-S2b" to "K3",
			"S1-S2c" to "K4",
			"S1-S2d" to "K5",
			"S1-S3" to "K6",
			"S2-B" to "K7",
			"S3-B" to "K8"
		)
		assertThat(table.keyOfAlias("K3")).isEqualTo("S1-S2b")
		assertThat(table.keyOfAlias("S1-S2b")).isEqualTo(null)
	}
}
