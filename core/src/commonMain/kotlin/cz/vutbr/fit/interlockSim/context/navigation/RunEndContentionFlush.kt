/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

/**
 * The end-of-run flush of blocked-path contention, kernel side only (Issue #1460).
 *
 * Its only owner is [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext.run], once, after the
 * kernel stopped. The flush empties the contention map, so a mid-run call would bring back the
 * Issue #612 false auto-pause. It used to be a member of the dispatcher-visible
 * [PathReservationService], guarded by convention only; it is `internal` here, so no module but
 * `:core` can reach it (`FlushUnresolvedConflictsReachTest` pins that). The live, non-destructive
 * read of the same tracking is [ContentionQuery], which stays public.
 *
 * [DefaultPathReservationService] does not implement it: it holds one as the internal
 * [DefaultPathReservationService.runEndContentionFlush], because an override of an internal interface
 * member would stay public in that public class. A test double of [PathReservationService] that is not
 * a [DefaultPathReservationService] has no flush and is skipped at the run end (logged at debug), which
 * is what a relaxed mock returning an empty list did before.
 *
 * @since Issue #1460 (the method since Issue #612)
 */
internal fun interface RunEndContentionFlush {
	/**
	 * Emit [BlockEvent.ReservationConflictDetected] for every blocked-path contention
	 * that is still unresolved when the simulation ends. This is the "unresolved by
	 * end of run" signal for genuine, never-clearing contention (e.g. a real deadlock),
	 * as distinct from routine "train waits its turn, then proceeds" contention -- however
	 * long that takes mid-run -- which always resolves (via [PathReservationService.reservePath]
	 * `Success` or [PathReservationService.releasePath]) before the run ends and is therefore never
	 * reported this way.
	 *
	 * Must be called exactly once, after [cz.vutbr.fit.interlockSim.context.SimulationContext.run]
	 * has fully returned (see [cz.vutbr.fit.interlockSim.context.DefaultSimulationContext]'s
	 * post-loop cleanup). The caller is responsible for delivering the returned events to
	 * whatever is listening for [BlockEvent]s -- this method intentionally does not emit
	 * them onto the simulation's own event bus, since that bus stops delivering events once
	 * the run has ended.
	 *
	 * @param simulationEndTime Simulation clock value to stamp on the returned event(s).
	 * @return Events for contention that was never resolved before the run ended;
	 *         empty if there is none.
	 * @since Issue #612 (Goal 3 SP2 follow-up)
	 */
	fun flushUnresolvedConflicts(simulationEndTime: Double): List<BlockEvent.ReservationConflictDetected>
}
