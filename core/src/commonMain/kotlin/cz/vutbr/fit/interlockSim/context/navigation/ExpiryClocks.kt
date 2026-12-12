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
 * The read side of [ExpiryClocks], for a clock that lives outside the kernel (the orphan reservation sweeper of
 * `:dispatcher-agent`). [NONE] is the reading of a run that has no seam: nothing frozen, no floor.
 *
 * @since Issue #1484
 */
interface ExpiryClockReading {
	/** Whether the expiry clocks of [trainId]'s holding stand still now (a hold is live on the train). */
	fun isFrozen(trainId: String): Boolean

	/**
	 * The simulated time from which [trainId]'s clocks count at the earliest: its latest thaw or restart; `null`
	 * when there was none. A clock started before the floor counts from the floor.
	 */
	fun floor(trainId: String): Double?

	companion object {
		/** Nothing frozen, no floor: the clocks run as they always did. */
		val NONE: ExpiryClockReading =
			object : ExpiryClockReading {
				override fun isFrozen(trainId: String): Boolean = false

				override fun floor(trainId: String): Double? = null
			}
	}
}

/**
 * The seam of the three expiry clocks of a train's holding (Issue #1484 row (a), ruling C1; command-model ADR part 2
 * §2.5, RCE 1b): the registration age of the kernel expiry, its stall clock ([TailStallTracker]) and the orphan
 * sweeper's holding clock. While a hold is live on a train, all three stand still ([freeze]); when it ends they
 * restart from zero ([thaw]), so a give-way is never ended by a counted `EXPIRY`. A route renewal (#1589) restarts
 * the same clocks through [restart].
 *
 * The floor is per train and only moves forward: the time of the train's latest thaw or restart. A clock reads
 * `max(own start, floor)`. With nothing frozen and no floor, every reading is the one the clocks gave before this
 * seam existed, so a run with no hold is unchanged (#895).
 *
 * One instance per simulation context (Koin `scoped` in the simulation scope), reached through
 * [RoutingServices.getExpiryClocks]. Simulation thread only.
 *
 * @since Issue #1484
 */
class ExpiryClocks : ExpiryClockReading {
	private val frozen = mutableSetOf<String>()
	private val floors = mutableMapOf<String, Double>()

	/** Stops the clocks of [trainId]'s holding until [thaw]. */
	fun freeze(trainId: String) {
		frozen += trainId
	}

	/** Restarts the clocks of [trainId]'s holding from [now]: the end of its hold. */
	fun thaw(
		trainId: String,
		now: Double
	) {
		frozen -= trainId
		restart(trainId, now)
	}

	/** Restarts the clocks of [trainId]'s holding from [now]; an earlier [now] than the floor changes nothing. */
	fun restart(
		trainId: String,
		now: Double
	) {
		val current = floors[trainId]
		if (current == null || now > current) floors[trainId] = now
	}

	/**
	 * Forgets every frozen train and every floor, at the end of a run (the train-lifecycle port's `forgetRun`):
	 * simulated time restarts at 0 in the next run of the context, so a floor of this run would hold back the clocks
	 * of a train of the same name there.
	 */
	fun clear() {
		frozen.clear()
		floors.clear()
	}

	override fun isFrozen(trainId: String): Boolean = trainId in frozen

	override fun floor(trainId: String): Double? = floors[trainId]
}
