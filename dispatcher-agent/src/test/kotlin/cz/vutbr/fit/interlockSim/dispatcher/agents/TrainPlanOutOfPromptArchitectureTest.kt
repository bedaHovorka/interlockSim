/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Goal 9B SP13.6 (Issue #1644): the static train plan stays out of the prompt (AA-40).
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The static train plan of Issue #1644 reaches the LLM only through the route cost of #1443 part (a) (agent-architect
 * ruling, 2026-12-12): before that leaf, no cycle-message or system-prompt renderer of `:dispatcher-agent` reads it.
 * The renderers and the system prompt live in this package ([CompactTextRenderer], [DeltaRenderer],
 * [SchematicRenderer], [CompositeTickRenderer], [PromptVariant], [KoogAgentFactory]); a V2 renderer joins them here.
 * So no source of the package names a plan type, by import or inline.
 *
 * When the cost block of #1443 part (a) is decided at the Order 9 replan, a plan line, if wanted, moves this pin with
 * its own part budget (#1637).
 */
class TrainPlanOutOfPromptArchitectureTest {
	private companion object {
		val AGENTS_ROOT_SPELLINGS =
			listOf(
				"src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/agents",
				"dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/agents"
			)

		val PLAN_TYPES = listOf("TrainPlan", "TrainPlanHolder", "PlannedTrainReading", "PlannedTrainCategory")

		fun namesAPlanType(line: String): Boolean = PLAN_TYPES.any { Regex("\\b$it\\b").containsMatchIn(line) }
	}

	private val agentSources: List<File> by lazy {
		val dir =
			AGENTS_ROOT_SPELLINGS.map(::File).firstOrNull { it.isDirectory }
				?: error("Source root not found under any of ${AGENTS_ROOT_SPELLINGS.joinToString(", ")}")
		dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
	}

	@Test
	fun `no renderer or system-prompt source names the train plan`() {
		val hits =
			agentSources.flatMap { file ->
				file.readLines().withIndex().filter { (_, line) -> namesAPlanType(line) }.map {
					"${file.name}:${it.index + 1}: ${it.value.trim()}"
				}
			}

		assertThat(hits).isEmpty()
	}

	@Test
	fun `the scan reads the renderers and catches a plan import`() {
		val names = agentSources.map { it.name }

		assertThat(names).contains("CompactTextRenderer.kt")
		assertThat(names).contains("KoogAgentFactory.kt")
		assertThat(names).contains("PromptVariant.kt")
		assertThat(
			listOf("import cz.vutbr.fit.interlockSim.ports.TrainPlan", "val p: PlannedTrainReading").filter(::namesAPlanType)
		).isNotEmpty()
		assertThat(listOf("val trainPlanner = 1", "TrainPlans()").filter(::namesAPlanType)).isEmpty()
	}
}
