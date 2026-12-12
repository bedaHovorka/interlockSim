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

import kotlinx.serialization.Serializable

/**
 * Reason why a dispatcher run ended.
 *
 * Carried in [DispatcherRunSnapshot] so that downstream aggregators can distinguish clean
 * completions from aborts when computing success-rate denominators.
 *
 * @since Issue #845 (SP2c.22 — run identity and per-run JSON persistence)
 */
@Serializable
enum class RunEndCause {
	/** The simulation reached its scheduled end time without interruption. */
	NATURAL_COMPLETION,

	/** A human operator stopped the simulation via the GUI or API before natural end. */
	MANUAL_STOP,

	/**
	 * The simulation event queue drained before the requested end time — every process
	 * terminated or blocked permanently; a deadlock is the usual cause.
	 *
	 * This is distinct from [TIMEOUT_ABORT]: the simulation itself stopped short, not the
	 * sweep driver's wall-clock watchdog.  A railway deadlock is a simulation defect worth
	 * investigating; a wall-clock kill means the box was too slow or too loaded.
	 *
	 * @since Issue #909 (SP2c — disambiguate TERMINATED_EARLY from TIMEOUT_ABORT)
	 */
	TERMINATED_EARLY,

	/**
	 * The run reached its end time, but the railway achieved nothing: no train completed a
	 * journey and none left through an exit point.
	 *
	 * Distinct from [TERMINATED_EARLY], whose event queue drained early. A starved run looks
	 * healthy from the outside — the clock reached the horizon and every process was still
	 * alive — so without this value it is recorded as [NATURAL_COMPLETION] and counted by
	 * [RunReportAggregator.runPassed] as a **passing** data point. A measured GUI run at
	 * `tickPeriodMs=20000` did exactly that: journeys 0/7, trains exited 0, and
	 * `completedNaturally=true`.
	 *
	 * The verdict comes from [RailwayOutcome] alone, because the GUI always reaches its end
	 * time in wall-clock terms and so the headless time-shortfall check cannot see this at
	 * all. See [RailwayProgress] for the exact rule and for why it is threshold-free.
	 *
	 * @since Issue #930 (Wave 3 — GUI starvation flag)
	 */
	STARVED,

	/**
	 * A watchdog or wall-clock budget expired and the sweep driver forcibly killed the JVM.
	 *
	 * The simulation may have been making progress at the time of the kill; the failure
	 * reflects infrastructure capacity (slow or loaded machine), not a railway defect.
	 * Use [TERMINATED_EARLY] for a run whose own event queue drained prematurely.
	 */
	TIMEOUT_ABORT,

	/** An unhandled exception or fatal error ended the run abnormally. */
	CRASH,

	/**
	 * A simulation process died of a plain failure, so the simulation context stopped the run at the model
	 * time of the failure and recorded [DispatcherRunSnapshot.processFailure] (Issue #1112); the main
	 * process's death (Issue #1361) is one case of it.
	 *
	 * Distinct from [CRASH]: the run itself ran, its run end was delivered and its run record is complete up
	 * to the failure, and the failure is named. A [CRASH] is a run nothing recorded, the sweep driver's
	 * verdict on a child that died. Distinct from [TERMINATED_EARLY]: the run did not drain or stop short on
	 * its own, a defect ended it.
	 *
	 * @since Issue #1112 (schema version 18)
	 */
	PROCESS_FAILED,

	/**
	 * The kernel's continuous integration restarted more often in a row than its retry bound allows
	 * (kDisco#85), so `Simulation.run` gave up (Issue #1112). No process failed.
	 *
	 * Distinct from [CRASH] for the same reason as [PROCESS_FAILED]: the run ran, its run end was delivered
	 * and its record exists; the engine named why it stopped. Distinct from [PROCESS_FAILED]: the model's
	 * continuous part, not one process, could not advance the clock.
	 *
	 * @since Issue #1112 (schema version 18)
	 */
	ENGINE_RETRY_BOUND,

	/**
	 * The run watchdog's engine-liveness trigger ended the run (Issue #1485, trigger 1): wall time ran past the
	 * budget while simulated time did not advance (the kDisco F1 shape). Producer: #1485 PR B.
	 *
	 * Distinct from [TIMEOUT_ABORT], the sweep driver's external kill of the JVM: this verdict comes from
	 * inside the run and names a stall, not a slow machine. Never clean; counted as aborted.
	 *
	 * @since Issue #1485 (schema version 20)
	 */
	ENGINE_STALLED,

	/**
	 * The run watchdog's idle-work trigger ended the run (Issue #1485, trigger 2): a train had actionable work
	 * and no command was carried out for longer than the idle bound, counted in simulated seconds at the
	 * control step. The one end cause of a lost or silent model.
	 *
	 * Distinct from [STARVED], a run that reached its end time with no train out: this run was stopped early,
	 * at the simulated time the bound ran out. Never clean; counted as aborted.
	 *
	 * @since Issue #1485 (schema version 20)
	 */
	DISPATCHER_IDLE,

	/**
	 * The dispatcher failure bound ended the run (Issue #1585, closing #1574): the dispatcher thread or the routing
	 * thread failed too often in a row, and the simulation thread ended the run at its next control step. A silent
	 * LLM cycle is no failure; this names a dispatcher that is broken, not a model that is quiet.
	 *
	 * Distinct from [CRASH]: the run ran, its run end was delivered and its record exists. Distinct from
	 * [DISPATCHER_IDLE]: the dispatcher did not stay quiet, its threads threw. Never clean; counted as aborted. A
	 * replay refuses it: the failures happen on wall-clock threads, at times no replay can know.
	 *
	 * @since Issue #1585 (schema version 27, provisional)
	 */
	DISPATCHER_FAILURE_BOUND
}
