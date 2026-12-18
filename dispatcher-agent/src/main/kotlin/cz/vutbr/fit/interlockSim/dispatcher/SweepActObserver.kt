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

import cz.vutbr.fit.interlockSim.context.isProcessControl
import cz.vutbr.fit.interlockSim.dispatcher.planner.CountedAutomatic
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Sees each counted act of the [OrphanReservationSweeper] (Issue #1622, ruling F1 option A): rows C4-C6, called on
 * the simulation thread right after the act's counter was raised, once per act, never on a deferral retry or a
 * release that changed nothing.
 *
 * The observer must be quick and must never call back into a reservation seam. A plain failure is contained and
 * logged; kDisco's process control passes.
 *
 * @since Issue #1622 (Goal 9B SP10.7)
 */
fun interface SweepActObserver {
	/** The sweeper acted on [owner]'s holding under [row] ([CountedAutomatic.SWEEP_STALE] and its siblings) at [simTime]. */
	fun onAct(
		owner: String,
		row: CountedAutomatic,
		simTime: Double
	)
}

/**
 * The one [SweepActObserver] slot of a sweeper (Issue #1622). Empty by default; only the GUI installs an observer,
 * before `run()`, and with none the sweeper does no work for it.
 *
 * Set once, before the run (ruling F1 condition 4). The slot seals at the run's first counted act, which reads it
 * through [observerForRun], not at `run()`: from that read on [install] refuses any observer but the one it had. A
 * different observer installed after `run()` but before the first act would still be taken; the GUI, the only
 * installer, installs before `run()`, so that window is never used. [install] also takes one observer, and the same
 * one again (a GUI start of a context that has run), but refuses a different one.
 *
 * @since Issue #1622 (Goal 9B SP10.7)
 */
class SweepActObservers {
	private val logger = KotlinLogging.logger {}

	/** Whether a failing observer was logged at WARN already: later failures log at DEBUG. */
	private var warned = false

	/** The installed observer, or `null`. Written before the run on the GUI thread, read on the simulation thread. */
	@Volatile
	var observer: SweepActObserver? = null
		private set

	/** Whether a counted act has read the slot ([observerForRun]); from then on the observer cannot change. */
	@Volatile
	private var sealed: Boolean = false

	/**
	 * Installs [observer].
	 *
	 * @throws IllegalStateException when a different observer is installed already, or when the run has read the
	 *   slot ([observerForRun]) and [observer] is not the one it had
	 */
	fun install(observer: SweepActObserver) {
		val current = this.observer
		check(current == null || current === observer) { "A sweep act observer is installed already" }
		check(!sealed || current === observer) { "A sweep act observer cannot be installed once the run has started" }
		this.observer = observer
	}

	/**
	 * The sweeper's read of the slot at each counted act (simulation thread): the installed observer, or `null`. The
	 * first read seals the slot, so a later [install] can no longer change what the run sees.
	 */
	fun observerForRun(): SweepActObserver? {
		if (!sealed) sealed = true
		return observer
	}

	/** Hands one act to [observer], containing its plain failure; process control and an [Error] pass. */
	internal fun notify(
		observer: SweepActObserver,
		owner: String,
		row: CountedAutomatic,
		simTime: Double
	) {
		try {
			observer.onAct(owner, row, simTime)
		} catch (e: Exception) {
			if (isProcessControl(e)) throw e
			val message = { "The sweep act observer failed on $row of $owner at t=$simTime; the sweep continues" }
			if (warned) logger.debug(e, message) else logger.warn(e, message)
			warned = true
		}
	}
}
