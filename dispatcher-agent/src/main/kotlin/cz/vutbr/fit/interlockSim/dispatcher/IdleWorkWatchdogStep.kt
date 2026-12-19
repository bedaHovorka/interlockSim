/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionOutcomeSink
import cz.vutbr.fit.interlockSim.dispatcher.planner.ActionPhase
import cz.vutbr.fit.interlockSim.exceptions.WatchdogStopCause
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.util.currentSimulationTime

/**
 * The idle-work trigger of the run watchdog (Issue #1485, trigger 2), armed around a dispatcher's control step:
 * it runs [delegate] (the applier's drain and whatever the wiring runs after it), then checks [watchdog] on the
 * simulation thread, so the verdict replays. On a fire it ends the run from inside through
 * [SimulationEnvironment.endRunByWatchdog] with [WatchdogStopCause.DISPATCHER_IDLE]; nothing crosses threads.
 *
 * A command carried out reaches [watchdog] through [Companion.commandSink], which the wiring puts in front of the
 * applier's action-outcome sink: only an [ActionPhase.APPLIED] outcome counts, by any author or none
 * (traffic-simulation-expert ruling R3), except a renewal (`renew_route`, Issue #1589): it is a drained command of its
 * author, but it lets no train move, so a dispatcher that only renews still reaches the idle bound
 * (traffic-simulation-expert ruling 2026-12-08, amending R3). A refusal ([ActionPhase.APPLIED_THEN_FAILED]), a `NoAction` and a
 * decision the MANUAL or SEMI_AUTO gate dropped never reach it as `APPLIED`, and neither do the automatics,
 * which never pass through the drain.
 *
 * SEMI_AUTO is intended to count as activity: its approval blocks the simulation thread with a modal dialog today
 * (ADR section 4), so simulated time and the idle clock stand still while the operator reads; an approval commits
 * as an APPLIED outcome and resets the clock. MANUAL differs because the operator acts outside the drain, where the
 * sink cannot see it. After #1440 the flow is pause, approve, resume, and a pause also freezes simulated time.
 *
 * Armed only where a model or its CI twin dispatches (ruling R8): the LLM wiring of `ExampleRegistry` and the
 * scripted CI twin. A rule-based control arm never wraps its listener in this step.
 *
 * [actionableWork] is `ShuntingLoop.hasActionableWork` (ruling R3), passed as a function because this module
 * does not see the kDisco supertypes of the loop.
 *
 * @property delegate The control step this step wraps and runs first.
 * @property watchdog The idle clock of this run.
 * @since Issue #1485 (Goal 9B SP5.12)
 */
class IdleWorkWatchdogStep(
	val delegate: ControlStepListener,
	private val actionableWork: () -> Boolean,
	private val env: SimulationEnvironment,
	val watchdog: IdleWorkWatchdog,
	private val modeState: DispatcherModeState? = null
) : ControlStepListener {
	override fun onControlStep() {
		delegate.onControlStep()
		val manual = modeState?.getEffectiveMode() == DispatcherMode.MANUAL
		if (watchdog.atControlStep(currentSimulationTime(), actionableWork(), manual)) {
			env.endRunByWatchdog(WatchdogStopCause.DISPATCHER_IDLE)
		}
	}

	companion object {
		/**
		 * The action-outcome sink to give the applier: it notes each [ActionPhase.APPLIED] outcome into
		 * [watchdog] at the current simulated time, except a renewal (Issue #1589), and passes every outcome on to
		 * [next]. The applier reports
		 * on the simulation thread; the driver thread reports only dropped batches, as [ActionPhase.EMITTED],
		 * which are never noted. [IdleWorkWatchdog] is not thread-safe, so this relies on that rule: an
		 * `APPLIED` outcome is reported on the simulation thread only (this module has no simulation-thread check
		 * to assert it). Must not log ([ActionOutcomeSink] contract). A companion function because
		 * the applier, which takes this sink, is built before the step that wraps it.
		 */
		fun commandSink(
			watchdog: IdleWorkWatchdog,
			next: ActionOutcomeSink
		): ActionOutcomeSink =
			ActionOutcomeSink { outcome ->
				if (outcome.phase == ActionPhase.APPLIED && outcome.subject?.command != RENEW_ROUTE_COMMAND) {
					watchdog.noteCommandCarriedOut(currentSimulationTime())
				}
				next.onActionOutcome(outcome)
			}
	}
}
