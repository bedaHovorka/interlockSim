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

import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore

/**
 * The held-signal marks of the context's [ClearedSignalLedger] (Issue #1484 row (a), ruling H1; command-model ADR
 * part 2 §2.5): while a hold is live, its signal shows no proceed aspect again. The train-lifecycle port marks the
 * hold signal at install and unmarks it at the end of the hold; every proceed writer asks before it writes.
 *
 * The marks are per semaphore, since the physical signal shows STOP to everyone. A STOP write always passes. The
 * question is asked in the negative ([isHeldSignal]) so that an unmarked signal, the state of every run without a
 * hold, reads exactly as before.
 *
 * Served by the context's [DefaultPathReservationService] through [RoutingServices.getHeldSignalMarks].
 * Simulation thread only.
 *
 * @since Issue #1484
 */
interface HeldSignalMarks {
	/** Marks [semaphore] as the signal of a live hold. */
	fun markHeldSignal(semaphore: DynamicRailSemaphore)

	/** Ends the mark of [semaphore] and forgets a clearing it did not get while marked. */
	fun unmarkHeldSignal(semaphore: DynamicRailSemaphore)

	/** Whether [semaphore] is the signal of a live hold, so no proceed aspect may be written to it. */
	fun isHeldSignal(semaphore: DynamicRailSemaphore): Boolean

	/** Whether route setting withheld a proceed aspect from [semaphore] since it was marked. */
	fun proceedSuppressedDuringHold(semaphore: DynamicRailSemaphore): Boolean

	/**
	 * Latches [semaphore] at STOP for the emergency channel (Issue #1484 row (b)): no proceed writer clears it until
	 * [liftEmergencyStop] or [clearEmergencyStops]. [drainTick] stamps the latch with the drain of the act that set it
	 * (Issue #1615): a regular command of that same drain cannot lift it ([isEmergencyStopSetAt]). Callers without an
	 * act name the neutral [UNSTAMPED] explicitly — its one intended user is the relatch of
	 * [cz.vutbr.fit.interlockSim.ports.EmergencyWorld.relatchEmergencyStop].
	 */
	fun markEmergencyStopped(
		semaphore: DynamicRailSemaphore,
		drainTick: Long
	)

	/** Whether the emergency latch of [semaphore] was set by an act of drain [drainTick] (Issue #1615). */
	fun isEmergencyStopSetAt(
		semaphore: DynamicRailSemaphore,
		drainTick: Long
	): Boolean

	/** Lifts the emergency latch of [semaphore]: a dispatcher route set from it commits. */
	fun liftEmergencyStop(semaphore: DynamicRailSemaphore)

	/** Lifts every emergency latch, at the run end. */
	fun clearEmergencyStops()

	/** Whether the emergency channel latched [semaphore] at STOP. */
	fun isEmergencyStopped(semaphore: DynamicRailSemaphore): Boolean

	/** Whether no proceed aspect may be written to [semaphore]: it is held ([isHeldSignal]) or emergency-stopped. */
	fun isProceedWithheld(semaphore: DynamicRailSemaphore): Boolean

	companion object {
		/** The stamp of a latch no drain owns: a regular command of any drain may lift it. */
		const val UNSTAMPED: Long = Long.MIN_VALUE

		/** No marks: marking does nothing and no signal reads as held, so nothing is gated. */
		val NONE: HeldSignalMarks =
			object : HeldSignalMarks {
				override fun markHeldSignal(semaphore: DynamicRailSemaphore) = Unit

				override fun unmarkHeldSignal(semaphore: DynamicRailSemaphore) = Unit

				override fun isHeldSignal(semaphore: DynamicRailSemaphore): Boolean = false

				override fun proceedSuppressedDuringHold(semaphore: DynamicRailSemaphore): Boolean = false

				override fun markEmergencyStopped(
					semaphore: DynamicRailSemaphore,
					drainTick: Long
				) = Unit

				override fun isEmergencyStopSetAt(
					semaphore: DynamicRailSemaphore,
					drainTick: Long
				): Boolean = false

				override fun liftEmergencyStop(semaphore: DynamicRailSemaphore) = Unit

				override fun clearEmergencyStops() = Unit

				override fun isEmergencyStopped(semaphore: DynamicRailSemaphore): Boolean = false

				override fun isProceedWithheld(semaphore: DynamicRailSemaphore): Boolean = false
			}
	}
}
