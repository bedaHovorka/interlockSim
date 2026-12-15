/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.9 (Issue #1641): the scripted twin of the LLM arm's wiring, a test seam.
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSource
import cz.vutbr.fit.interlockSim.dispatcher.planner.CommandSourceKind
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultDispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherArm
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunParameters
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import java.util.UUID

/**
 * A scripted command source for the LLM arm's wiring (Issue #1641): a deterministic planner in place of the model,
 * so a test can check what the run record of an LLM example holds with no live model (R51). Production never builds
 * one; [ExampleRegistry.llmShuntingLoopExample] wires the model when none is given.
 *
 * @property name the script's name, recorded as the run's command source (`SCRIPTED`) and model field
 * @property planner builds the scripted planner for the run's context and loop
 */
internal class ScriptedLlmSource(
	val name: String,
	val planner: (DefaultSimulationContext, ShuntingLoop) -> DispatcherPlanner
)

/**
 * Wires [scripted] onto [loop] the way [ExampleRegistry.llmShuntingLoopExample] wires the model (Issue #1641): the LLM
 * arm's routed path (the routing thread, the low-level queue, the drain) with its command stream [stream], the
 * idle-work watchdog of a planner override, and a run recorder of the LLM arm. What differs is only what a model
 * needs: the planner is [ScriptedLlmSource.planner], its decisions go over under author [ActionAuthor.LLM], the run's
 * command source is `SCRIPTED` with the script name (#1474 Q2, as the #1479 adapter records it), and the planner is
 * synchronous, so the driver runs lock-stepped with the simulation thread ([NoOpSimulationController], the barrier of
 * Issue #907) instead of being paced against a model's latency.
 *
 * The barrier orders driver-before-drain but does not wait for the routing thread to post the batch, so the checks
 * that read the routed stream are written lag-tolerant (O<=N<=D and invariants, never tick-exact values). Seeded
 * delay coverage of the routed path lives in `:dispatcher-agent` (`RoutedLockStep`, `RoutedRecordReplayDelayTest`);
 * tick-exact stream facts for this twin would need a scripted-only routing-completion handshake at the chain X+Y
 * join.
 */
internal fun ExampleRegistry.wireScriptedLlmArm(
	context: DefaultSimulationContext,
	loop: ShuntingLoop,
	scripted: ScriptedLlmSource,
	stream: ExampleRegistry.StreamSetup
) {
	val scope = context.scope
	val recorder =
		DefaultDispatcherRunRecorder(
			runId = scope.get<DispatcherRunConfig>().runId ?: UUID.randomUUID().toString(),
			arm = DispatcherArm.LLM_TOOL_CALLING,
			params =
				RunParameters(
					tickPeriodMs = 0L,
					historyN = 0,
					temperature = 0.0,
					maxActionsPerTick = Int.MAX_VALUE,
					model = "scripted:${scripted.name}",
					seed = null
				)
		)
	recorder.recordCommandSource(CommandSource(CommandSourceKind.SCRIPTED, scripted.name))
	scope.declare<DispatcherRunRecorder>(recorder)
	wireDispatcherAgent(
		context,
		loop,
		NoOpSimulationController,
		plannerOverride = PlannerOverride(scripted.planner(context, loop), routedAuthor = ActionAuthor.LLM),
		barrierControlStep = true,
		stream = stream
	)
}
