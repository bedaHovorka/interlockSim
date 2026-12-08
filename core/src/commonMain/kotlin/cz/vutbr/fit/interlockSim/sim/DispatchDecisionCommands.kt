/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import cz.vutbr.fit.interlockSim.command.HighLevelCommand

/**
 * The [HighLevelCommand] this decision is, with no change of meaning, so every arm that still produces
 * [DispatchDecision]s (the rule-based dispatcher, the V1 tools) reaches the translator (Issue #1480,
 * command-model ADR part 2 §2.7):
 *
 * | Decision | Command |
 * |---|---|
 * | [DispatchDecision.ApproveTrain] | [HighLevelCommand.ApproveTrain] |
 * | [DispatchDecision.ReservePath] | [HighLevelCommand.ReservePath] |
 * | [DispatchDecision.RequestRoute] | [HighLevelCommand.RequestRoute] (V1) |
 * | [DispatchDecision.ReleaseRoute] | [HighLevelCommand.CancelTrainRoutes] (V1 by-train cancel) |
 * | [DispatchDecision.HoldTrain] | [HighLevelCommand.HoldFor] (transitional, until #1483) |
 * | [DispatchDecision.NoAction] | [HighLevelCommand.NoOp] |
 * | [DispatchDecision.SetSignalAspect], [DispatchDecision.SetSwitchPosition] | `null`: no command form (ADR part 2 §2.4) |
 *
 * The two `null` subtypes lost their only producer with `PathCommandTranslator` and are deleted when
 * [DispatchDecision] retires (SP11); an applier that still receives one keeps today's direct port call.
 *
 * @since Issue #1480 (Goal 9B SP5.7)
 */
fun DispatchDecision.toHighLevelCommand(): HighLevelCommand? =
	when (this) {
		is DispatchDecision.ApproveTrain -> HighLevelCommand.ApproveTrain(trainId)
		is DispatchDecision.ReservePath -> HighLevelCommand.ReservePath(trainId, fromSemaphoreName, toTargetName)
		is DispatchDecision.RequestRoute -> HighLevelCommand.RequestRoute(trainName, fromEndpointName, toEndpointName)
		is DispatchDecision.ReleaseRoute -> HighLevelCommand.CancelTrainRoutes(trainName)
		is DispatchDecision.HoldTrain -> HighLevelCommand.HoldFor(trainId, holdDurationSeconds)
		DispatchDecision.NoAction -> HighLevelCommand.NoOp()
		is DispatchDecision.SetSignalAspect,
		is DispatchDecision.SetSwitchPosition -> null
	}
