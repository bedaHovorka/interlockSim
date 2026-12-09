/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import cz.vutbr.fit.interlockSim.objects.cells.Signal

/**
 * A [HoldWorld] as plain values for the hold-table tests: the test moves the trains by editing the sets.
 *
 * - [active]: the approved trains;
 * - [signalAhead]: each train's hold signal;
 * - [aspects]: the signals' aspects; [aspectWrites] records every write;
 * - [occupying] and [holding]: per train, the points bounding a block it occupies, or occupies or reserves;
 * - [held], [suppressed], [frozen], [thawed]: the held-signal marks and the expiry clocks (Issue #1484);
 * - [withRouteAhead]: the trains with a reserved block ahead; here also the trains whose reserved route runs on
 *   through their hold signal, so [reclearForRoute] clears it to [continuationAspects] (default FREE). A test of
 *   the release over a cancelled or replaced route needs the real blocks: `TrainLifecyclePortReleaseRouteTest`.
 */
internal class FakeHoldWorld(
	var time: Double = 0.0
) : HoldWorld {
	val active = mutableSetOf<String>()
	val signalAhead = mutableMapOf<String, String>()
	val aspects = mutableMapOf<String, Signal>()
	val aspectWrites = mutableListOf<Triple<String, Signal, String>>()
	val occupying = mutableMapOf<String, MutableSet<String>>()
	val holding = mutableMapOf<String, MutableSet<String>>()
	val withRouteAhead = mutableSetOf<String>()
	val continuationAspects = mutableMapOf<String, Signal>()
	var reads: Int = 0

	/** The signals marked held now (Issue #1484); [suppressed]: those whose clearing route setting withheld. */
	val held = mutableSetOf<String>()
	val suppressed = mutableSetOf<String>()

	/** The trains whose expiry clocks are frozen now; [thawed]: every thaw, in order. */
	val frozen = mutableSetOf<String>()
	val thawed = mutableListOf<String>()

	/** How many times the expiry clocks were cleared (a run end, F2 of the #1610 review). */
	var clocksCleared: Int = 0
	private val watchers = mutableListOf<(String, Set<String>) -> Unit>()

	/** How many latch subscriptions are live now. */
	val watcherCount: Int get() = watchers.size

	/** Moves [train] onto a block bounded by [points]: it occupies and holds it. */
	fun onto(
		train: String,
		vararg points: String
	) {
		occupying.getOrPut(train) { mutableSetOf() }.addAll(points)
		holding.getOrPut(train) { mutableSetOf() }.addAll(points)
	}

	/** Moves [train] off every block bounded by [point]. */
	fun offOf(
		train: String,
		point: String
	) {
		occupying[train]?.remove(point)
		holding[train]?.remove(point)
	}

	/** An occupancy event between two control steps: [train] entered a block bounded by [points]. */
	fun occupationEvent(
		train: String,
		vararg points: String
	) {
		watchers.forEach { it(train, points.toSet()) }
	}

	override fun simTime(): Double {
		reads++
		return time
	}

	override fun isActive(train: String): Boolean {
		reads++
		return train in active
	}

	override fun holdSignalOf(train: String): String? {
		reads++
		return if (train in active) signalAhead[train] else null
	}

	override fun aspectOf(signal: String): Signal? {
		reads++
		return aspects[signal]
	}

	override fun setAspect(
		signal: String,
		aspect: Signal,
		train: String
	): Boolean {
		aspectWrites += Triple(signal, aspect, train)
		aspects[signal] = aspect
		return true
	}

	override fun occupiesBlockBoundedBy(
		train: String,
		point: String
	): Boolean {
		reads++
		return point in occupying[train].orEmpty()
	}

	override fun holdsBlockBoundedBy(
		train: String,
		point: String
	): Boolean {
		reads++
		return point in holding[train].orEmpty()
	}

	override fun hasRouteAhead(train: String): Boolean {
		reads++
		return train in withRouteAhead
	}

	override fun reclearForRoute(
		train: String,
		signal: String
	): Boolean {
		reads++
		if (train !in withRouteAhead) return false
		return setAspect(signal, continuationAspects[signal] ?: Signal.FREE, train)
	}

	override fun markHeld(signal: String) {
		held += signal
	}

	override fun unmarkHeld(signal: String) {
		held -= signal
		suppressed -= signal
	}

	override fun proceedSuppressed(signal: String): Boolean = signal in suppressed

	override fun isEmergencyStopped(signal: String): Boolean = false

	override fun freezeClocks(train: String) {
		frozen += train
	}

	override fun clearClocks() {
		clocksCleared++
	}

	override fun thawClocks(train: String) {
		frozen -= train
		thawed += train
	}

	override fun watchOccupations(onOccupied: (train: String, boundaryNames: Set<String>) -> Unit) {
		watchers += onOccupied
	}

	override fun stopWatchingOccupations() {
		watchers.clear()
	}
}
