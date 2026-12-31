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

import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.resolveTrainId
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.standingAtSignalName
import java.util.concurrent.atomic.AtomicReference

/**
 * The last refusal of a request for one train: the typed [denial], the simulated time [simTime] of it, and the [place]
 * of the train then: the name of the signal ahead, `null` in the entry queue.
 */
data class TrainRefusal(
	val denial: Denial,
	val simTime: Double,
	val place: String? = null
)

/** A train that waits for the dispatcher, and its last [refusal]: `null` when none is recorded or it is too old. */
data class WaitingTrain(
	val trainId: String,
	val refusal: TrainRefusal?
)

/**
 * The last refusal per train, for the dispatcher dock (Issue #1937). Display only: no prompt, no run JSON and no
 * decision reads it.
 *
 * Two threads write: the simulation thread (the applier's outcomes) and the dispatcher thread (only tool rejections
 * write there; the dropped-actions path names no train, so the board ignores it). The map is immutable and is replaced
 * atomically; a write never logs, never waits and never throws. The dock reads [waitingTrains] on the event dispatch
 * thread, from this map and the published [DispatchLoopSnapshot].
 *
 * A refusal stops being shown when an approval or a route of its train is applied, when the train no longer waits at
 * the refusal's place, or after [MAX_AGE_SECONDS] of simulated time. The map entry itself leaves on an applied action
 * or at the next write past the age; at the same place within the age a past refusal shows again. Each write also
 * drops entries that are too old, so a run without an end time does not collect them.
 */
class LastRefusalBoard : ActionOutcomeSink {
	@Volatile
	private var snapshotSource: (() -> DispatchLoopSnapshot)? = null

	private val refusals = AtomicReference<Map<String, TrainRefusal>>(emptyMap())

	/** How many refusals the board holds, for tests. */
	internal val size: Int
		get() = refusals.get().size

	/** Hands the board the published snapshot of its run, at wiring. */
	fun attach(source: () -> DispatchLoopSnapshot) {
		snapshotSource = source
	}

	/** Notes a refused request of a waiting train, or clears it after an applied one. Any thread; never logs. */
	override fun onActionOutcome(outcome: ActionOutcome) {
		val subject = outcome.subject?.takeIf { it.command in REQUESTS } ?: return
		val view = snapshotSource?.invoke() ?: return
		val trainId = resolveTrainId(subject.trainId, trainsOf(view)) ?: return
		val denial = outcome.denial
		if (denial != null) {
			// The first copy of a repeated request stands, and its own outcome says more than "duplicate".
			if (denial.code == DenialCode.DUPLICATE_ACTION_THIS_TICK) return
			val now = view.snapshot.simTime
			val refusal = TrainRefusal(denial, now, placeOf(trainId, view))
			refusals.updateAndGet { known -> known.filterValues { it.isRecent(now) } + (trainId to refusal) }
		} else if (outcome.phase == ActionPhase.APPLIED) {
			refusals.updateAndGet { it - trainId }
		}
	}

	/**
	 * The trains that wait now: first those in the entry queue, then those that stand at a signal at stop. A train that
	 * makes a planned stop does not wait. `null` for a run that does not feed the board (no [attach]). Any thread.
	 */
	fun waitingTrains(): List<WaitingTrain>? {
		val view = snapshotSource?.invoke() ?: return null
		val known = refusals.get()
		val queued = view.queuedTrains.map { it.trainId }
		val standing =
			view.snapshot.trainPerceptions
				.filter(::waitsAtSignal)
				.map { it.trainId }
		return (queued + standing).distinct().map { trainId ->
			val refusal = known[trainId]?.takeIf { it.isRecent(view.snapshot.simTime) && it.place == placeOf(trainId, view) }
			WaitingTrain(trainId, refusal)
		}
	}

	private fun TrainRefusal.isRecent(now: Double): Boolean = now - simTime <= MAX_AGE_SECONDS

	/** The signal ahead of the train, `null` for a train that is not on the network (the entry queue). */
	private fun placeOf(
		trainId: String,
		view: DispatchLoopSnapshot
	): String? =
		view.snapshot.trainPerceptions
			.firstOrNull { it.trainId == trainId }
			?.signalAheadName

	/** `isDwelling` does not help here: it is true for every train that stands. */
	private fun waitsAtSignal(train: TrainPerceptionReading): Boolean =
		train.standingAtSignalName() != null &&
			train.signalAheadAspect == Signal.STOP &&
			!train.isStationDwelling

	private fun trainsOf(view: DispatchLoopSnapshot): Set<String> =
		view.queuedTrains.mapTo(HashSet()) { it.trainId }.apply { view.snapshot.trainPerceptions.mapTo(this) { it.trainId } }

	companion object {
		/** How long a refusal is shown, in simulated seconds: an older one says nothing about the state now. */
		const val MAX_AGE_SECONDS: Double = 60.0

		/** The commands that ask for something for a train, as [ActionSubject.command] names them; a release is none.
		 * Keep in step with [cz.vutbr.fit.interlockSim.dispatcher.AppliedCommandViews.recordedAs]: a request command
		 * missing here never reaches the dock (pinned by the `recordedAs` tripwire test). */
		internal val REQUESTS =
			setOf("approve_train", "request_route", "reserve_path", "set_route", "reroute")
	}
}
