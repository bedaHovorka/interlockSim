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

import cz.vutbr.fit.interlockSim.context.rethrowProcessControl
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.concurrent.Volatile

/**
 * The counted-automatic row of one expiry act (Issue #1622): rows C1-C3 of the #1475 counted automatics, all of
 * author `EXPIRY`. Core's own ids, so core never depends on the dispatcher's `CountedAutomatic`; the GUI maps them.
 *
 * @since Issue #1622 (Goal 9B SP10.7)
 */
enum class ExpiryActRow {
	/** C1: a whole holding released on the loop tick ([ExpiryTotalsQuery.wholeHoldingExpiryActs]). */
	WHOLE_HOLDING,

	/** C2: the stalled tail of an occupying train released on the loop tick ([ExpiryTotalsQuery.tailExpiryActs]). */
	OCCUPYING_TAIL,

	/** C3: either kind, run at the top of another train's request ([ExpiryTotalsQuery.requestExpiryActs]). */
	ON_REQUEST
}

/**
 * Sees each counted expiry act (Issue #1622, ruling F1 option A): called on the simulation thread right after the
 * act's counter was raised, once per act, never on a deferral retry, a refused release or a release that threw.
 *
 * The observer must be quick and must never call back into a reservation seam (the expiry is in the middle of a
 * reservation call). A plain failure is contained and logged; kDisco's process control passes.
 *
 * @since Issue #1622 (Goal 9B SP10.7)
 */
fun interface ExpiryActObserver {
	/** [trainId]'s holding was acted on under [row] at simulated time [simTime]. */
	fun onAct(
		trainId: String,
		row: ExpiryActRow,
		simTime: Double
	)
}

/**
 * The one [ExpiryActObserver] slot of a simulation context (Issue #1622), scoped like `ExpiryClocks`: the
 * reservation service's expiry reads it, the GUI installs its observer before `run()`. Empty by default; the
 * console, `:fast-sim`, the synchronous wiring and the sweep never install one, and with none the expiry does no
 * work for it.
 *
 * Set once, before the run (ruling F1 condition 4). The slot seals at the run's first counted act, which reads it
 * through [observerForRun], not at `run()`: from that read on [install] refuses any observer but the one it had. A
 * different observer installed after `run()` but before the first act would still be taken; the GUI, the only
 * installer, installs before `run()`, so that window is never used. [install] also takes one observer, and the same
 * one again (a GUI start of a context that has run), but refuses a different one.
 *
 * @since Issue #1622 (Goal 9B SP10.7)
 */
class ExpiryActObservers {
	/** The installed observer, or `null`. Written before the run on the GUI thread, read on the simulation thread. */
	@Volatile
	var observer: ExpiryActObserver? = null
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
	fun install(observer: ExpiryActObserver) {
		val current = this.observer
		check(current == null || current === observer) { "An expiry act observer is installed already" }
		check(!sealed || current === observer) { "An expiry act observer cannot be installed once the run has started" }
		this.observer = observer
	}

	/**
	 * The expiry's read of the slot at each counted act (simulation thread): the installed observer, or `null`. The
	 * first read seals the slot, so a later [install] can no longer change what the run sees.
	 */
	fun observerForRun(): ExpiryActObserver? {
		if (!sealed) sealed = true
		return observer
	}
}

private val logger = KotlinLogging.logger {}

/**
 * Hands one act to [observer], containing its plain failure (Issue #1622): logged at WARN unless [warnedBefore],
 * at DEBUG then. kDisco's process control is rethrown; an [Error] is never caught.
 *
 * @return whether the observer failed (so the caller can keep its WARN-once state)
 */
internal fun notifyExpiryAct(
	observer: ExpiryActObserver,
	trainId: String,
	row: ExpiryActRow,
	simTime: Double,
	warnedBefore: Boolean
): Boolean =
	try {
		observer.onAct(trainId, row, simTime)
		false
	} catch (e: Exception) {
		rethrowProcessControl(e)
		val message = { "The expiry act observer failed on $row of $trainId at t=$simTime; the expiry continues" }
		if (warnedBefore) logger.debug(e, message) else logger.warn(e, message)
		true
	}
