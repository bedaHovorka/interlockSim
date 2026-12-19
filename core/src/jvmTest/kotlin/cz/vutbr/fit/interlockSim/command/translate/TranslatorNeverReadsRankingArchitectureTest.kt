/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480, ADR part 2 named test): the translator reads the route table, never the ranking.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.SectionCost
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.SourceScan
import org.junit.jupiter.api.Test
import java.io.File

/**
 * ADR part 1 §1 and part 2 §2.3 (R6): the translator reads the route table and never the #1488 ranking,
 * and never breaks a tie by cost. Two parts:
 *
 * - a source scan of the translator package for every cost input the ranking is built from (the table's
 *   section costs and their fields, the path cost functions, a ranker);
 * - a behavioural pin: of two routes to one target, one far cheaper, neither is chosen without `via`.
 */
class TranslatorNeverReadsRankingArchitectureTest {
	private companion object {
		val ROOT_SPELLINGS =
			listOf(
				"src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/translate",
				"core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/translate"
			)

		val RANKING_INPUT =
			Regex("""\bsectionCosts\b|\bSectionCost\b|\bPathCost\w*|\w*Rank\w*|\blengthMetres\b|\bmaxSpeedMps\b|\.seconds\b""")
	}

	private val translatorSources: List<File> by lazy {
		SourceScan.kotlinFiles(SourceScan.directory(*ROOT_SPELLINGS.toTypedArray()))
	}

	@Test
	fun `no translator source reads a cost or a ranking`() {
		val hits =
			translatorSources.flatMap { file ->
				val lines = file.readLines()
				SourceScan
					.codeLines(lines)
					.withIndex()
					.filter { (_, code) -> RANKING_INPUT.containsMatchIn(code) }
					.map { "${file.name}:${it.index + 1}: ${lines[it.index].trim()}" }
			}

		assertThat(hits).isEmpty()
		assertThat(translatorSources.size).isGreaterThan(3)
	}

	@Test
	fun `a much cheaper route does not break the tie`() {
		fun route(
			key: String,
			seconds: Double
		) = RouteTableEntry(
			"S1",
			"S2",
			key,
			listOf("$key-s"),
			listOf(SectionCost("$key-s", 100.0, 10.0, seconds)),
			emptyList(),
			emptyList(),
			null
		)
		val table =
			RouteTable(
				mapOf(RoutePair("S1", "S2") to RouteLookup.Found(listOf(route("slow", 900.0), route("fast", 1.0)))),
				emptyMap()
			)

		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(),
				table,
				listOf(HighLevelCommand.SetRoute("T1", "S2")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.batch.commands).isEmpty()
		val denial = translation.refusals.single().denial
		assertThat(denial.code).isEqualTo(DenialCode.AMBIGUOUS_TARGET)
		// The aliases of the keys "fast" (K1) and "slow" (K2), in key order, never in cost order (Issue #1639).
		assertThat(denial.alternatives).containsExactly("K1", "K2")
	}
}
