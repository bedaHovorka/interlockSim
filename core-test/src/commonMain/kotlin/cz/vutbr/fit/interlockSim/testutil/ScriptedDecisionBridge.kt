/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Test utility: the bridge from a scripted high-level command to today's decision (Issue #1478)
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.sim.DispatchDecision

/**
 * The [DispatchDecision] that carries out a scripted [HighLevelCommand] on today's apply paths
 * (`applyDecision`, `ActuatorCommandQueue`), with no change of meaning.
 *
 * Test-only and temporary: [ScriptedPlanner] writes [HighLevelCommand]s since #1478, but no translator
 * runs yet. #1480 wires the source into the translator and the low-level queue and removes this bridge.
 * Only the commands a script writes today have a decision; any other fails loudly.
 *
 * @since Issue #1478 (Goal 9B SP5.5)
 */
fun HighLevelCommand.toDispatchDecision(): DispatchDecision =
	when (this) {
		is HighLevelCommand.ApproveTrain -> DispatchDecision.ApproveTrain(train)
		is HighLevelCommand.ReservePath -> DispatchDecision.ReservePath(train, fromSemaphoreName, toTargetName)
		is HighLevelCommand.RequestRoute -> DispatchDecision.RequestRoute(train, fromName, toName)
		is HighLevelCommand.NoOp -> DispatchDecision.NoAction
		else -> throw IllegalArgumentException("A scripted $this has no DispatchDecision until #1480")
	}
