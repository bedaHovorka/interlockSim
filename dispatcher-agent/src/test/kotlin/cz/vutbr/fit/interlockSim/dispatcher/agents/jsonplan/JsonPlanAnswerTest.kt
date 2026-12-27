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
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameter
import cz.vutbr.fit.interlockSim.dispatcher.agents.DomainToolParameterType
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ToolGroupRegistry
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2.V2ToolInputs
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * The strict, all-or-nothing parser of a JSON-plan answer ([JsonPlanAnswer.parse], Issue #1632): every malformed
 * entry rejects the whole answer with a [SerializationException], which the adapter names `PARSE_ERROR`.
 */
class JsonPlanAnswerTest {
	/** A tool with the parameter types no V2 tool has: integer, float and enum. */
	private val typed: DomainTool =
		object : DomainTool {
			override val name: String = "typed"
			override val description: String = "A tool with an integer, a float and an enum argument"
			override val parameters: List<DomainToolParameter> =
				listOf(
					DomainToolParameter("count", "An integer", DomainToolParameterType.Integer, required = false),
					DomainToolParameter("ratio", "A float", DomainToolParameterType.Float, required = false),
					DomainToolParameter(
						"side",
						"An enum",
						DomainToolParameterType.Enum(listOf("left", "right")),
						required = false
					)
				)

			override suspend fun execute(args: Map<String, Any?>): ToolResult = ToolResult.Success("ok")
		}

	private val tools: List<DomainTool> =
		ToolGroupRegistry().assembleV2Tools(V2ToolInputs(RouteTable.EMPTY, { DispatchLoopSnapshot.EMPTY }), SinkHolder()) +
			typed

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

	@ParameterizedTest
	@ValueSource(strings = ["7", "true", "1.5", "[\"T1\"]", "{}"])
	fun `a string argument of another JSON type rejects the answer`(value: String) {
		assertRejected("""{"actions":[{"action":"set_route","train":$value,"target":"S5"}]}""")
	}

	@ParameterizedTest
	@ValueSource(strings = ["\"true\"", "1", "\"yes\""])
	fun `a boolean argument of another JSON type rejects the answer`(value: String) {
		assertRejected("""{"actions":[{"action":"cancel_route","route":"R4","emergency":$value}]}""")
	}

	@Test
	fun `a JSON boolean is kept as a boolean`() {
		assertThat(argsOf("""{"actions":[{"action":"cancel_route","route":"R4","emergency":true}]}"""))
			.isEqualTo(mapOf("route" to "R4", "emergency" to true))
	}

	@ParameterizedTest
	@ValueSource(strings = ["\"3\"", "2.5", "true"])
	fun `an integer argument of another JSON type rejects the answer`(value: String) {
		assertRejected("""{"actions":[{"action":"typed","count":$value}]}""")
	}

	@ParameterizedTest
	@ValueSource(strings = ["\"2.5\"", "false"])
	fun `a float argument of another JSON type rejects the answer`(value: String) {
		assertRejected("""{"actions":[{"action":"typed","ratio":$value}]}""")
	}

	@ParameterizedTest
	@ValueSource(strings = ["\"up\"", "1"])
	fun `an enum argument outside its entries rejects the answer`(value: String) {
		assertRejected("""{"actions":[{"action":"typed","side":$value}]}""")
	}

	/**
	 * By default, kotlinx.serialization stops at 400 levels. Without that limit this answer ends in a
	 * StackOverflowError.
	 */
	@Test
	fun `a very deeply nested answer is rejected and does not overflow the stack`() {
		val depth = 100_000
		assertRejected("""{"actions":${"[".repeat(depth)}${"]".repeat(depth)}}""")
	}

	@Test
	fun `numbers and enum entries of their own type are accepted`() {
		assertThat(argsOf("""{"actions":[{"action":"typed","count":3,"ratio":2.5,"side":"left"}]}"""))
			.isEqualTo(mapOf("count" to "3", "ratio" to "2.5", "side" to "left"))
	}

	@ParameterizedTest
	@ValueSource(strings = ["[]", "\"actions\"", "{}", "{\"reason\":\"go\"}", "{\"actions\":{}}"])
	fun `an answer without an action list rejects the answer`(content: String) {
		assertRejected(content)
	}

	@ParameterizedTest
	@ValueSource(strings = ["\"set_route\"", "[]", "null", "7"])
	fun `an action that is no JSON object rejects the answer`(entry: String) {
		assertRejected("""{"actions":[{"action":"set_route","train":"T1","target":"S5"},$entry]}""")
	}

	@ParameterizedTest
	@ValueSource(strings = ["{\"train\":\"T1\",\"target\":\"S5\"}", "{\"action\":null}", "{\"action\":[]}"])
	fun `an action without a tool name rejects the answer`(entry: String) {
		assertRejected("""{"actions":[$entry]}""")
	}
}
