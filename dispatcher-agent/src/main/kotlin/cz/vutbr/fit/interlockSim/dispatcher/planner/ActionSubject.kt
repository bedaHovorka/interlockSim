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

/**
 * What an action was about: its command (the LLM-facing tool name, e.g. `request_route`), its train and its
 * endpoints (Issue #1464). It is the fixed prefix of a denial (#1463 Q5, TSE 7) and part of the `repeat`
 * identity, and it fills the `trainId` / `command` / `from` / `to` fields of a run JSON denial event.
 *
 * @property command The command, as the tool or `DispatchDecisionKind.commandType` names it.
 * @property trainId The train the command was for; empty when it names none.
 * @property from The origin endpoint; empty when the command has none.
 * @property to The target endpoint; empty when the command has none.
 */
data class ActionSubject(
	val command: String,
	val trainId: String,
	val from: String = "",
	val to: String = ""
)
