/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.doesNotContain
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolSurface
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.nio.file.Path

/**
 * Issue #1588: a report never pools runs with different tool names. [RunReportAggregator.aggregateByArm] keys an
 * arm's runs by their effective tool names (a run of an LLM arm recorded before schema 45 counts as V1), and the
 * rendered arm label names the surface only when it is not the default V1, so a V1-only report reads as before.
 */
class RunReportToolSurfaceSplitTest {
	private val aggregator =
		RunReportAggregator(
			mockk<RunSnapshotStore> {
				every { readAll(any<Path>()) } returns emptyList()
				every { write(any()) } throws UnsupportedOperationException("test-only store")
			}
		)

	private val llm = DispatcherArm.LLM_TOOL_CALLING

	private fun llmRun(
		runId: String,
		surface: ToolSurface?
	): DispatcherRunSnapshot =
		runSnapshot(runId = runId, arm = llm, model = "qwen")
			.copy(toolSurface = surface?.name, toolNames = surface?.toolNames)

	@Test
	fun `a V1 and a V2 run of one arm make two arm reports`() {
		val reports = aggregator.aggregateByArm(listOf(llmRun("v1", ToolSurface.V1), llmRun("v2", ToolSurface.V2)))

		val llmReports = reports.filter { it.arm == llm }
		assertThat(llmReports.map { it.label }).containsExactly(llm.name, "${llm.name} (V2)")
		assertThat(llmReports.map { it.runCount }).containsExactly(1, 1)
		assertThat(llmReports.map { report -> report.snapshots.map { it.runId } })
			.containsExactly(listOf("v1"), listOf("v2"))
		assertThat(llmReports.map { it.toolNames }).containsExactly(ToolSurface.V1.toolNames, ToolSurface.V2.toolNames)
	}

	@Test
	fun `the Arm Comparison shows a V1 and a V2 row of one arm apart`() {
		val md =
			aggregator.renderMarkdown(
				aggregator.aggregateByArm(listOf(llmRun("v1", ToolSurface.V1), llmRun("v2", ToolSurface.V2)))
			)

		val armRows =
			md
				.substringAfter("## Arm Comparison")
				.substringBefore("## ")
				.lines()
				.filter { it.startsWith("| ${llm.name}") }
		assertThat(armRows.map { it.split("|")[1].trim() }).containsExactly(llm.name, "${llm.name} (V2)")
		assertThat(armRows.map { it.split("|")[2].trim() }).containsExactly("1", "1")
	}

	@Test
	fun `a run recorded before the tool surface pools with a V1 run`() {
		val reports = aggregator.aggregateByArm(listOf(llmRun("historical", null), llmRun("v1", ToolSurface.V1)))

		val report = reports.single { it.arm == llm }
		assertThat(report.runCount).isEqualTo(2)
		assertThat(report.label).isEqualTo(llm.name)
	}

	@Test
	fun `a V1-only report renders exactly as one recorded before the tool surface`() {
		val v1 = listOf(llmRun("a", ToolSurface.V1), runSnapshot(runId = "rule"))
		val historical = listOf(llmRun("a", null), runSnapshot(runId = "rule"))

		val v1Reports = aggregator.aggregateByArm(v1)
		val v1Markdown = withoutTimestamp(aggregator.renderMarkdown(v1Reports))

		assertThat(v1Markdown)
			.isEqualTo(withoutTimestamp(aggregator.renderMarkdown(aggregator.aggregateByArm(historical))))
		assertThat(v1Reports.map { it.label }).isEqualTo(v1Reports.map { it.arm.name })
		assertThat(v1Markdown).doesNotContain("(V1)")
	}

	@Test
	fun `an arm without an LLM has no tool names`() {
		val report = aggregator.aggregateByArm(listOf(runSnapshot(runId = "rule"))).single { it.runCount == 1 }

		assertThat(report.arm).isEqualTo(DispatcherArm.RULE_BASED)
		assertThat(report.toolNames).isNull()
		assertThat(report.label).isEqualTo(DispatcherArm.RULE_BASED.name)
	}

	/** The report without its `Generated:` line, which carries the wall-clock time of the render. */
	private fun withoutTimestamp(md: String): String =
		md.lines().filterNot { it.startsWith("Generated:") }.joinToString("\n")
}
