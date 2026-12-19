/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.jsonplan

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainTool
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Test

/**
 * The strict, all-or-nothing parser of a JSON-plan answer ([JsonPlanAnswer.parse], Issue #1632): every malformed
 * entry rejects the whole answer with a [SerializationException], which the adapter names `PARSE_ERROR`.
 */
class JsonPlanAnswerTest {
	private val tools: List<DomainTool> =
		ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder())

	private fun parse(content: String): JsonPlanAnswer = JsonPlanAnswer.parse(content, tools)

	private fun assertRejected(content: String) {
		assertFailure { parse(content) }.isInstanceOf(SerializationException::class)
	}

	private fun argsOf(content: String): Map<String, Any?> = parse(content).actions.single().args

	@Test
	fun `an unknown key with a null value rejects the answer`() {
		assertRejected("""{"actions":[{"action":"set_route","train":"T1","target":"S5","foo":null}]}""")
	}

	@Test
	fun `an unknown key with a value rejects the answer`() {
		assertRejected("""{"actions":[{"action":"set_route","train":"T1","target":"S5","foo":"x"}]}""")
	}

	@Test
	fun `a null for a required argument is a missing argument and rejects the answer`() {
		assertRejected("""{"actions":[{"action":"set_route","train":"T1","target":null}]}""")
	}

	@Test
	fun `a null for an optional argument leaves it out`() {
		assertThat(argsOf("""{"actions":[{"action":"set_route","train":"T1","target":"S5","via":null}]}"""))
			.isEqualTo(mapOf("train" to "T1", "target" to "S5"))
	}
}
