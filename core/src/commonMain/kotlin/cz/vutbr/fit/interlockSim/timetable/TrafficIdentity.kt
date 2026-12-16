/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.9 (Issue #1641): the per-run identity of the traffic a run ran.
 */
package cz.vutbr.fit.interlockSim.timetable

/**
 * The arrival disturbance range of a timetable run (Issue #1641): the run-JSON key `disturbanceRange`.
 * [NONE] is a real timetable setting (planned times, the #1591 golden); generator traffic has no range at all.
 */
enum class DisturbanceRange {
	/** [ArrivalDisturbance.None]: every train enters at its planned time. */
	NONE,

	/** [ArrivalDisturbance.Normal]: the normal lateness range of a traffic seed. */
	NORMAL,

	/** [LateAndBunched]: the late-and-bunched range of Issue #1642. */
	LATE_AND_BUNCHED
}

/**
 * What identifies the traffic of one run (Issue #1641, ruled by the traffic-simulation-expert and the
 * kotlin-tech-lead): the four run-JSON keys `trafficSeed`, `timetableRevision`, `timetableLevel` and
 * `disturbanceRange`, which Goal 9C needs to tell runs of different traffic apart. The entry lateness of each train is
 * not stored: it follows from these four.
 *
 * @property trafficSeed the seed the traffic was built from, the replay header's `seed`: the generator seed of random
 *   traffic, the disturbance seed of a timetable run. Never the LLM sampling seed (`RunParameters.seed`).
 * @property timetableRevision [PrahaPeakTimetable.REVISION] of a timetable run; `null` for generator traffic
 * @property timetableLevel the [PrahaPeakTimetable.Level] a timetable run ran; `null` for generator traffic
 * @property disturbanceRange the [DisturbanceRange] of a timetable run; `null` for generator traffic
 * @since Issue #1641 (Goal 9B SP13.9)
 */
data class TrafficIdentity(
	val trafficSeed: Long,
	val timetableRevision: Int? = null,
	val timetableLevel: PrahaPeakTimetable.Level? = null,
	val disturbanceRange: DisturbanceRange? = null
) {
	companion object {
		/** Random traffic of the train generator with [seed]: no timetable. */
		fun generator(seed: Long): TrafficIdentity = TrafficIdentity(seed)

		/** The timetable [level] under [disturbance], built from the traffic seed [seed]. */
		fun timetable(
			seed: Long,
			level: PrahaPeakTimetable.Level,
			disturbance: ArrivalDisturbance
		): TrafficIdentity =
			TrafficIdentity(
				trafficSeed = seed,
				timetableRevision = PrahaPeakTimetable.REVISION,
				timetableLevel = level,
				disturbanceRange =
					when (disturbance) {
						ArrivalDisturbance.None -> DisturbanceRange.NONE
						is ArrivalDisturbance.Normal -> DisturbanceRange.NORMAL
					}
			)

		/** The late-and-bunched range [disturbance] on its level ([LateAndBunched.LEVEL]), seeded by its own seed. */
		fun lateAndBunched(disturbance: LateAndBunched): TrafficIdentity =
			TrafficIdentity(
				trafficSeed = disturbance.seed,
				timetableRevision = PrahaPeakTimetable.REVISION,
				timetableLevel = LateAndBunched.LEVEL,
				disturbanceRange = DisturbanceRange.LATE_AND_BUNCHED
			)
	}
}
