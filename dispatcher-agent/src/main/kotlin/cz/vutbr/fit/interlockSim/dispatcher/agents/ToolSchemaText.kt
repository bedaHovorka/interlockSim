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

/**
 * The text of the tool schemas a call sends the model, as the prompt budget measures it (Issue #1637): per tool its
 * name, description and every parameter, the same text `ToolSurfaceVersionTest` recorded the V1 and V2 sizes on
 * (#1639). Koog sends the schemas as JSON; the braces and quotes it adds are left to the calibration factor.
 */
object ToolSchemaText {
	/** The schema text of [tools]. */
	fun of(tools: List<DomainTool>): String =
		tools.joinToString("\n") { tool ->
			"${tool.name}|${tool.description}|" +
				tool.parameters.joinToString(";") { "${it.name}:${it.type}:${it.required}:${it.description}" }
		}
}
