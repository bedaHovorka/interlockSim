/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotEqualTo
import cz.vutbr.fit.interlockSim.dispatcher.DispatchAction
import cz.vutbr.fit.interlockSim.dispatcher.agents.EmittedActionSink
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.NoOpTool
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The V2 `no_op(reason?)` (Issue #1639; ADR part 2 §2.3): the V1 tool's action with the V2 text. It emits the same
 * silent-cycle `NoOp`, takes a reason of at most eight words (a longer one is cut, never refused), and leaves the
 * V1 `no_op` schema untouched.
 */
class V2NoOpToolTest {
	private val emitted = mutableListOf<DispatchAction>()
	private val holder = SinkHolder().also { it.current = EmittedActionSink { action -> emitted += action } }

	@Test
	fun `a V2 no_op emits the silent-cycle NoOp, with or without a long reason`() {
		val tool = V2NoOpTool(holder)

		val plain = runBlocking { tool.execute(emptyMap()) }
		val long = runBlocking { tool.execute(mapOf("reason" to "one two three four five six seven eight nine ten")) }

		assertThat(plain).isInstanceOf(ToolResult.Success::class)
		assertThat(long).isInstanceOf(ToolResult.Success::class)
		assertThat(emitted).containsExactly(DispatchAction.NoOp, DispatchAction.NoOp)
	}

	@Test
	fun `the V2 text differs from V1, which keeps its own`() {
		val v1 = NoOpTool(holder)
		val v2 = V2NoOpTool(holder)

		assertThat(v2.name).isEqualTo(v1.name)
		assertThat(v2.description).isNotEqualTo(v1.description)
		assertThat(v2.parameters.single().description).isEqualTo("Optional: why, in at most 8 words")
	}
}
