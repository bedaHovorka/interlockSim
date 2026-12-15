/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Goal 9B SP13.8 (Issue #1640): the capacity per through route stays out of the prompt (AA-40 style).
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The capacity per through route of Issue #1640 is not shown to the LLM in Order 8 (agent-architect ruling,
 * 2026-12-15): it reaches the LLM only through the route cost of #1443 part (a) (Order 9). No cycle-message or
 * system-prompt source of this package ([CompactTextRenderer], [DeltaRenderer], [SchematicRenderer],
 * [CompositeTickRenderer], [PromptVariant], [KoogAgentFactory]) names the value, its parts or its builder.
 */
class ThroughRouteCapacityOutOfPromptArchitectureTest {
	private companion object {
		val AGENTS_ROOT_SPELLINGS =
			listOf(
				"src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/agents",
				"dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/agents"
			)

		val CAPACITY_TYPES = listOf("ThroughRouteCapacity", "PairCapacity", "StationTrackLength", "throughRouteCapacityOf")

		fun namesACapacityType(line: String): Boolean = CAPACITY_TYPES.any { Regex("\\b$it\\b").containsMatchIn(line) }
	}

	private val agentSources: List<File> by lazy {
		val dir =
			AGENTS_ROOT_SPELLINGS.map(::File).firstOrNull { it.isDirectory }
				?: error("Source root not found under any of ${AGENTS_ROOT_SPELLINGS.joinToString(", ")}")
		dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
	}

	@Test
	fun `no renderer or system-prompt source names the capacity per through route`() {
		val hits =
			agentSources.flatMap { file ->
				file.readLines().withIndex().filter { (_, line) -> namesACapacityType(line) }.map {
					"${file.name}:${it.index + 1}: ${it.value.trim()}"
				}
			}

		assertThat(hits).isEmpty()
	}

	@Test
	fun `the scan reads the renderers and catches a capacity import`() {
		val names = agentSources.map { it.name }

		assertThat(names).contains("CompactTextRenderer.kt")
		assertThat(names).contains("KoogAgentFactory.kt")
		assertThat(names).contains("PromptVariant.kt")
		assertThat(
			listOf(
				"import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity",
				"val c: PairCapacity"
			).filter(::namesACapacityType)
		).isNotEmpty()
		assertThat(listOf("val throughRouteCapacityUsed = 1", "PairCapacityX()").filter(::namesACapacityType)).isEmpty()
	}
}
