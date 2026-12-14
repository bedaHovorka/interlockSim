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
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import org.junit.jupiter.api.Test
import java.security.MessageDigest

/**
 * The versioned tool surface (Issue #1588; ADR part 2 §2.3): V1 is today's schema byte for byte and the default
 * surface, every frozen variant maps to it, and V2 (under construction) expects the five tools built so far.
 */
class ToolSurfaceVersionTest {
	private val registry = ToolGroupRegistry()

	/** Every byte of a tool schema the model is sent: name, description and each parameter. */
	private fun schemaOf(tools: List<DomainTool>): String =
		tools.joinToString("\n") { tool ->
			"${tool.name}|${tool.description}|" +
				tool.parameters.joinToString(";") { "${it.name}:${it.type}:${it.required}:${it.description}" }
		}

	private fun sha256(text: String): String =
		MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

	@Test
	fun `the V1 schema is byte-equal to the schema before the versioned surface`() {
		val v1 = registry.assembleAllTools(setOf("A", "S1"), SinkHolder())

		assertThat(v1.map { it.name }).containsExactly(*ToolSurface.V1.toolNames.toTypedArray())
		assertThat(sha256(schemaOf(v1))).isEqualTo(V1_SCHEMA_SHA256)
	}

	@Test
	fun `V1 is the default surface and every frozen variant maps to it`() {
		assertThat(ToolSurface.DEFAULT).isEqualTo(ToolSurface.V1)
		assertThat(PromptVariant.DEFAULT.toolSurface).isEqualTo(ToolSurface.V1)
		listOf(PromptVariant.BASELINE, PromptVariant.REVISED, PromptVariant.REVISED_STRUCTURAL).forEach {
			assertThat(it.toolSurface, name = it.name).isEqualTo(ToolSurface.V1)
		}
		assertThat(ActuatorToolSurface.ALLOWED_NAMES).isEqualTo(ToolSurface.V1.toolNames.toSet())
	}

	@Test
	fun `V2 expects the five tools built so far and the V2 variant maps to it`() {
		val v2 =
			registry.assembleV2Tools(V2ToolInputs(RouteTable.EMPTY) { DispatchLoopSnapshot.EMPTY }, SinkHolder())

		assertThat(PromptVariant.V2.toolSurface).isEqualTo(ToolSurface.V2)
		assertThat(v2.map { it.name })
			.containsExactly("approve_train", "set_route", "cancel_route", "renew_route", "no_op")
		ToolSurface.assertExactly(v2, ToolSurface.V2)
		assertFailure { ToolSurface.assertExactly(v2, ToolSurface.V1) }.isInstanceOf(IllegalArgumentException::class)
		assertFailure { ToolSurface.assertExactly(registry.assembleAllTools(emptySet()), ToolSurface.V2) }
			.isInstanceOf(IllegalArgumentException::class)
	}

	private companion object {
		/** The V1 schema of the integration base of #1588 PR 2, before the versioned surface existed. */
		const val V1_SCHEMA_SHA256 = "1824f109c6901f0d46a0ae43b39f5b44d6e5b561e1ba5306c084e21e70a72942"
	}
}
