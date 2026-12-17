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

import cz.ksimulantenbande.kdisco.SimulationEvent
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.guardedRecipient
import cz.vutbr.fit.interlockSim.exceptions.SimulationStalled

/**
 * A fact about the run that the metrics service counts toward its run-end accounting
 * (Issue #1304, Goal 6 SP6), emitted where no event existed before: the counters that lived on the
 * loop processes (route grants, refused reservations, entry failures), the watchdog stall, the
 * orphan-sweeper releases and the loop's end-time branch.
 *
 * Delivered as a kDisco `SimulationEvent.Custom` payload, synchronously on the simulation thread;
 * send it with [emitRunAccountingEvent] and subscribe through [onRunAccountingEvent] before `run()`.
 * A listener must only record: it runs inside the process that emitted the event.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
sealed interface RunAccountingEvent {
	/**
	 * Simulation time of the fact.
	 *
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	val time: Double

	/**
	 * A reservation request was granted: one dispatcher route grant in `ShuntingLoop` (counted there
	 * as a block transition), one entry-to-exit route in `MultiTrainLoop`.
	 *
	 * @property trainId Name of the train the route was granted to.
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	data class RouteGranted(
		val trainId: String,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * A reservation request was refused.
	 *
	 * @property trainId Name of the train that asked.
	 * @property kind Why it was refused.
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	data class ReservationRefused(
		val trainId: String,
		val kind: FailedReservationKind,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * `MultiTrainLoop` gave up the entry of a train (Issue #1148); [time] is the failure's own time.
	 *
	 * @property failure The structured record the loop also keeps in `getEntryFailures`.
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	data class EntryFailed(
		val failure: MultiTrainLoop.EntryFailure
	) : RunAccountingEvent {
		override val time: Double
			get() = failure.simTime
	}

	/**
	 * The deadlock watchdog is about to abort the run (Issue #1154): the data of [SimulationStalled].
	 *
	 * @property cycle Names of the trains in the wait-for cycle.
	 * @property knot Names of all deadlocked trains (Issue #1270).
	 * @property persistedTicks Dispatcher ticks the deadlock persisted.
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	data class Stalled(
		val cycle: List<String>,
		val knot: Set<String>,
		val persistedTicks: Int,
		override val time: Double
	) : RunAccountingEvent {
		/** @since Issue #1304 (Goal 6 SP6) */
		companion object {
			/**
			 * The event for a watchdog report.
			 *
			 * @since Issue #1304 (Goal 6 SP6)
			 */
			fun of(report: SimulationStalled): Stalled =
				Stalled(report.cycle, report.knot, report.persistedTicks, report.simTime)
		}
	}

	/**
	 * The dispatcher-agent orphan sweeper released a holding (Issue #847).
	 *
	 * @property trainId Owner of the released holding.
	 * @property kind Which of its counters the release adds to.
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	data class SweeperReleased(
		val trainId: String,
		val kind: SweeperReleaseKind,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * A train's entry was refused for a reason that can pass (Issue #1627): a blocked route, a capacity gate or a
	 * stale origin. A refused entry is a normal retry, not an error: the train waits for a release and is tried
	 * again. Announced once per wait, at its first refusal; a further refusal of the same wait announces nothing.
	 *
	 * @property trainId Name of the refused train.
	 * @since Issue #1627 (Goal 9B SP10.5)
	 */
	data class RefusedEntryWaitStarted(
		val trainId: String,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * The refused-entry wait of a train ended (Issue #1627): its entry was granted, it left the place it waited
	 * at, or its loop gave it up. A wait still open when the run ends gets no such event; the run end measures it.
	 *
	 * @property trainId Name of the train whose wait ended.
	 * @since Issue #1627 (Goal 9B SP10.5)
	 */
	data class RefusedEntryWaitEnded(
		val trainId: String,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * The main loop reached its end time and is about to stop the kernel.
	 *
	 * @since Issue #1304 (Goal 6 SP6)
	 */
	data class EndTimeReached(
		override val time: Double
	) : RunAccountingEvent

	/**
	 * A caller made one public route request of `PathReservationService` (Issue #1306, Goal 6 SP8):
	 * `reservePath` (the call the Goal 1B B5 cap counts), `reservePathToAny` or
	 * `reservePathToAnyNextSemaphore` (a train's own entry and next-signal requests), whatever its
	 * answer. Each public call counts once: the oriented `reservePathToAnyNextSemaphore` overload
	 * delegates without counting twice, and the internal per-target attempts are not counted.
	 *
	 * @property trainId Name of the train that asked.
	 * @since Issue #1306 (Goal 6 SP8)
	 */
	data class ReservePathCalled(
		val trainId: String,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * A switch-constrained route search stopped at its node budget and the pair is treated as having
	 * no route (Issue #1306, Goal 6 SP8; the search of Issue #1151). Announced once per search, where
	 * the budget WARN line is logged; a cached search answered again is not announced again.
	 *
	 * @property start Start separator of the search, as the WARN line names it.
	 * @property target Target separator of the search, as the WARN line names it.
	 * @property nodeBudget The budget that was exhausted.
	 * @property expandedNodes Nodes expanded before the stop.
	 * @since Issue #1306 (Goal 6 SP8)
	 */
	data class RouteSearchBudgetExceeded(
		val start: String,
		val target: String,
		val nodeBudget: Int,
		val expandedNodes: Int,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * A train's entry was tried once (Issue #1645): on `ShuntingLoop` one result of the `InOutWorker` entry
	 * reservation, on `MultiTrainLoop` one attempt of its entry. A capacity refusal of
	 * `ShuntingLoop.approveQueuedTrain` is not an entry attempt (traffic-simulation-expert ruling, 2026-12-14).
	 *
	 * @property trainId Name of the train.
	 * @since Issue #1645 (Goal 9B SP13.7)
	 */
	data class EntryAttempted(
		val trainId: String,
		override val time: Double
	) : RunAccountingEvent

	/**
	 * A train reached a count bound that stops the run (Issue #1645): one of the `Train` no-path bounds, just
	 * before its `errorStop`. `MultiTrainLoop`'s attempt cap is announced by [EntryFailed] with
	 * `ATTEMPTS_EXHAUSTED`, which the run end reads as [RetryCap.MAX_ENTRY_ATTEMPTS].
	 *
	 * @property trainId Name of the train.
	 * @property cap The bound it reached.
	 * @since Issue #1645 (Goal 9B SP13.7)
	 */
	data class RetryCapReached(
		val trainId: String,
		val cap: RetryCap,
		override val time: Double
	) : RunAccountingEvent
}

/**
 * Which orphan-sweeper counter a [RunAccountingEvent.SweeperReleased] adds to.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
enum class SweeperReleaseKind {
	/** A whole un-travelled route held unchanged past the threshold (`staleReleaseCount`). */
	STALE,

	/** The un-travelled tail of a train that occupies the rest of its route (`partialReleaseCount`). */
	PARTIAL
}

/**
 * The run has ended: the kDisco kernel has stopped (Issue #1304, Goal 6 SP6).
 *
 * Not emitted on the bus -- `emitCustom` is a no-op once the kernel has stopped. The simulation
 * context delivers it directly to the raw listeners registered before `run()`, as a
 * `SimulationEvent.Custom` payload, after the end-of-run contention flush; subscribe through
 * [onRunEnded]. Delivered on the thread that ran the simulation.
 *
 * @property time Kernel clock at the end of the run.
 * @property endTimeReached `true` when the main loop announced [RunAccountingEvent.EndTimeReached]:
 *   it stopped the run at its end time, rather than the run ending early (queue drained, watchdog,
 *   manual or error stop).
 * @property wallSeconds Wall-clock seconds the kDisco kernel ran, read from the platform's monotonic
 *   clock by the simulation context around the kernel run (Issue #1306, Goal 6 SP8): the one place
 *   every harness passes through. Context set-up, XML loading and JVM start-up are not included.
 * @property refusedEntries The trains still waiting at their InOut on a refused entry route when the
 *   kernel stopped, read by the simulation context from its InOut workers
 *   ([InOutWorker.refusedEntry], Issue #1457), sorted by train name; empty when none waits.
 * @since Issue #1304 (Goal 6 SP6)
 */
data class RunEnded(
	val time: Double,
	val endTimeReached: Boolean,
	val wallSeconds: Double,
	val refusedEntries: List<RefusedEntry> = emptyList()
)

/**
 * Send [event] on the kDisco event bus, guarded so that announcing it never changes the run (see
 * [emitCustomGuarded]); a no-op outside a running simulation. Public so the `:dispatcher-agent`
 * orphan sweeper can announce its releases without a kDisco dependency of its own.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
fun emitRunAccountingEvent(event: RunAccountingEvent) = emitCustomGuarded(event)

/**
 * The raw kDisco listener behind [onRunAccountingEvent]: the typed lane's [guardedRecipient], so a
 * [listener] that throws an ordinary exception is logged at WARN and the event still reaches the
 * subscribers after it, while kDisco's process control (`CancellationException`, kDisco's
 * `ProcessTerminatedException`) passes, so [emitCustomGuarded] can unwind the emitting process (Issue
 * #1324).
 *
 * Kept as a named function so tests can wire it onto a bare kDisco `Simulation`.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
internal fun runAccountingRecipient(listener: (RunAccountingEvent) -> Unit): (SimulationEvent) -> Unit =
	guardedRecipient({ it as? RunAccountingEvent }, listener)

/**
 * Subscribe to [RunAccountingEvent]s. Sugar over [SimulationEnvironment.onSimulationEvent], with its
 * contract: register before `run()`, delivered synchronously on the simulation thread. A [listener]
 * that throws is logged at WARN and the event still reaches the subscribers after it, except for
 * kDisco's process control, which [runAccountingRecipient] rethrows.
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
fun SimulationEnvironment.onRunAccountingEvent(listener: (RunAccountingEvent) -> Unit) =
	onSimulationEvent(runAccountingRecipient(listener))

/**
 * The raw kDisco listener behind [onRunEnded]: the typed lane's [guardedRecipient] (Issue #1324). Kept as
 * a named function so tests can wire it onto a bare kDisco `Simulation`.
 *
 * @since Issue #1324
 */
internal fun runEndedRecipient(listener: (RunEnded) -> Unit): (SimulationEvent) -> Unit =
	guardedRecipient({ it as? RunEnded }, listener)

/**
 * Subscribe to [RunEnded]. Sugar over [SimulationEnvironment.onSimulationEvent]: register before
 * `run()`. A [listener] that throws is logged at WARN and the event still reaches the subscribers
 * after it, except for kDisco's process control (a `CancellationException`, a listener terminating
 * the running process), which [runEndedRecipient] rethrows. The context delivers `RunEnded` after the
 * kernel stopped, one listener at a time, so a rethrow there leaves `run()` only after every run-end
 * listener and the cleanup (Issue #1324).
 *
 * @since Issue #1304 (Goal 6 SP6)
 */
fun SimulationEnvironment.onRunEnded(listener: (RunEnded) -> Unit) = onSimulationEvent(runEndedRecipient(listener))
