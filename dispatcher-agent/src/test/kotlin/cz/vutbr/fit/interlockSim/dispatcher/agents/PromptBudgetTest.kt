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

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isTrue
import assertk.assertions.messageContains
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherModelProfiles
import org.junit.jupiter.api.Test

/**
 * The token budget per prompt part (Issue #1637, SP11.6): every part of the system prompt and of the cycle message
 * has its budget in one place, for V1 and V2; the budgets plus the profile's `num_predict` stay below `num_ctx`; a
 * static part over its budget fails at wiring, and a dynamic list part over its budget is cut by a written rule
 * with one "left out" line.
 */
class PromptBudgetTest {
	@Test
	fun `every part has a budget on both surfaces, and V2 alone spends tokens on YOUR ROUTES`() {
		ToolSurface.entries.forEach { surface ->
			PromptPart.entries.forEach { part ->
				assertThat(PromptBudget.budgetOf(surface, part) >= 0, name = "$surface $part").isTrue()
			}
		}
		assertThat(PromptBudget.budgetOf(ToolSurface.V1, PromptPart.YOUR_ROUTES)).isEqualTo(0)
		assertThat(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.YOUR_ROUTES)).isGreaterThan(0)
		assertThat(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.WORKED_EXAMPLES)).isEqualTo(0)
	}

	@Test
	fun `V2 splits 3,000 tokens between the train list and YOUR ROUTES at the hand-built peak, V1 is unchanged`() {
		// Issue #1249, agent-architect ruling D1: YOUR ROUTES took 300 of the train list's 2,000; the totals stay.
		assertThat(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.TRAINS)).isEqualTo(1_700)
		assertThat(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.YOUR_ROUTES)).isEqualTo(1_300)
		assertThat(PromptBudget.totalOf(ToolSurface.V2)).isEqualTo(8_100L)
		assertThat(PromptBudget.budgetOf(ToolSurface.V1, PromptPart.TRAINS)).isEqualTo(2_400)
		assertThat(PromptBudget.totalOf(ToolSurface.V1)).isEqualTo(12_400L)
	}

	@Test
	fun `the budgets plus num_predict of every shipped profile stay below its num_ctx`() {
		DispatcherModelProfiles.shipped.profiles.values.forEach { profile ->
			val surface = profile.promptVariant.toolSurface
			assertThat(
				PromptBudget.totalOf(surface) + (profile.expectedNumPredict ?: 0).toLong(),
				name = "${profile.id} budgets + num_predict"
			).isLessThan(profile.numCtx)
		}
	}

	@Test
	fun `the fit check fails when the budgets plus num_predict reach num_ctx`() {
		val total = PromptBudget.totalOf(ToolSurface.V2)

		assertThat(PromptBudget.fits(ToolSurface.V2, numCtx = total + 101L, numPredict = 100)).isTrue()
		assertThat(PromptBudget.fits(ToolSurface.V2, numCtx = total + 100L, numPredict = 100)).isFalse()
		assertThat(PromptBudget.fits(ToolSurface.V1, numCtx = PromptBudget.totalOf(ToolSurface.V1) + 1L, null)).isTrue()
	}

	@Test
	fun `calibrated tokens are the estimate times the profile factor, rounded up`() {
		val text = "Reserve ONE section at a time, never the whole station."
		val estimate = PromptTokenEstimate.of(text)

		assertThat(PromptBudget(ToolSurface.V1, tokenFactor = 1.0).tokensOf(text)).isEqualTo(estimate)
		assertThat(PromptBudget(ToolSurface.V1, tokenFactor = 1.5).tokensOf(text))
			.isEqualTo(kotlin.math.ceil(estimate * 1.5).toInt())
	}

	@Test
	fun `a static part over its budget fails with the part named`() {
		val budget = PromptBudget(ToolSurface.V2)
		val tooLong = "word ".repeat(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.TOOL_SCHEMAS) + 1)

		budget.requireStaticPartsFit(mapOf(PromptPart.PROCEDURE to "short", PromptPart.TOOL_SCHEMAS to "short"))
		assertFailure {
			budget.requireStaticPartsFit(mapOf(PromptPart.PROCEDURE to "short", PromptPart.TOOL_SCHEMAS to tooLong))
		}.isInstanceOf(IllegalStateException::class).messageContains("TOOL_SCHEMAS")
	}

	@Test
	fun `a dynamic list within its budget is kept whole, with no left-out line`() {
		val budget = PromptBudget(ToolSurface.V2)

		val fitted = budget.fitLines(PromptPart.TRAINS, listOf("- T1", "- T2")) { "… $it more trains not shown" }

		assertThat(fitted.lines).containsExactly("- T1", "- T2")
		assertThat(fitted.leftOut).isEqualTo(0)
		assertThat(fitted.cut).isFalse()
	}

	@Test
	fun `a dynamic list over its budget is cut from the end and ends with one left-out line`() {
		val budget = PromptBudget(ToolSurface.V2)
		val limit = PromptBudget.budgetOf(ToolSurface.V2, PromptPart.TRAINS)
		// Each line is four estimated tokens ("-", "Train", "#" and one digit), so as many lines as the budget has
		// tokens cannot fit.
		val lines = (1..limit).map { "- Train #${it % 10}" }

		val fitted = budget.fitLines(PromptPart.TRAINS, lines) { "… $it more trains not shown" }

		assertThat(fitted.cut).isTrue()
		assertThat(fitted.leftOut).isEqualTo(lines.size - (fitted.lines.size - 1))
		assertThat(fitted.lines.last()).isEqualTo("… ${fitted.leftOut} more trains not shown")
		assertThat(fitted.lines.dropLast(1)).isEqualTo(lines.take(fitted.lines.size - 1))
		assertThat(budget.tokensOf(fitted.lines.joinToString("\n")) <= limit, name = "within the budget").isTrue()
	}

	@Test
	fun `a header is measured with the lines, whole and cut, and is not returned`() {
		val budget = PromptBudget(ToolSurface.V2)
		val limit = PromptBudget.budgetOf(ToolSurface.V2, PromptPart.YOUR_ROUTES)
		// Four estimated tokens per line: the lines alone take the whole budget, so any header takes them over.
		val lines = (1..limit / 4).map { "- Route #${it % 10}" }
		val header = "YOUR ROUTES:"
		assertThat(budget.tokensOf(lines.joinToString("\n"))).isEqualTo(limit)

		val fitted = budget.fitLines(PromptPart.YOUR_ROUTES, lines, header = header) { "… $it more routes not shown" }

		assertThat(fitted.cut).isTrue()
		assertThat(fitted.lines.first()).isEqualTo(lines.first())
		val rendered = (listOf(header) + fitted.lines).joinToString("\n")
		assertThat(budget.tokensOf(rendered) <= limit, name = "header and kept lines within the budget").isTrue()
	}

	@Test
	fun `a profile whose num_ctx cannot hold the budgets and num_predict does not load`() {
		val text =
			"""
			small.tag=small:latest
			small.numCtx=8192
			small.expectedNumPredict=4096
			small.promptVariant=V2
			""".trimIndent()

		assertFailure { DispatcherModelProfiles.load(text.byteInputStream()) }
			.isInstanceOf(IllegalArgumentException::class)
			.messageContains("num_ctx")
	}

	@Test
	fun `a profile carries its calibration factor with its source, provisional unless measured`() {
		val text =
			"""
			p.tag=p:latest
			p.promptTokenFactor=1.08
			p.promptTokenFactorSource=measured 2026-12-20, three stations
			p.promptTokenFactorProvisional=false
			""".trimIndent()

		val profile = DispatcherModelProfiles.load(text.byteInputStream()).byId("p")!!

		assertThat(profile.promptTokenFactor).isEqualTo(1.08)
		assertThat(profile.promptTokenFactorSource).isEqualTo("measured 2026-12-20, three stations")
		assertThat(profile.promptTokenFactorProvisional).isFalse()
		DispatcherModelProfiles.shipped.profiles.values.forEach {
			assertThat(it.promptTokenFactorProvisional, name = "${it.id}: no shipped factor is measured yet").isTrue()
		}
	}

	@Test
	fun `a factor of zero or below is malformed`() {
		assertFailure {
			DispatcherModelProfiles.load("p.tag=p:latest\np.promptTokenFactor=0".byteInputStream())
		}.isInstanceOf(IllegalArgumentException::class).hasMessage("Profile 'p': promptTokenFactor must be > 0 and finite")
	}
}
