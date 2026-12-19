/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Goal 9B SP13.1 (Issue #1489): the peak-hour timetable for Praha hl.n.; production value since
 * SP13.2 (Issue #1590).
 */
package cz.vutbr.fit.interlockSim.timetable

import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop

/**
 * The peak-hour timetable for Praha hlavní nádraží (Goal 9B SP13.1, Issue #1489): one weekday hour,
 * 07:00-08:00, derived from the public timetable and scaled down by the track-count ratio, 9 model
 * station tracks against 22 real ones. Written by the railway-civil-engineer; the facts, estimates,
 * sources, the scaling and every simplification are in `docs/PRAHA_PEAK_TIMETABLE.md`.
 *
 * The timetable is fixed: the train list, planned times, InOut pairs, planned station tracks and
 * categories never change. The arrival disturbance a traffic seed varies (Issue #1447) is applied
 * around it by the code that runs it, not here.
 *
 * It targets the Station variant `praha-hlavni-nadrazi-station.xml`
 * ([BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH]), the network of the Praha examples. The
 * planned station tracks are the names `cz.vutbr.fit.interlockSim.sim.Station` derives for its
 * platform tracks, `k1` to `k9` in row order (`k9` is the bypass station track, unused here).
 *
 * Production reads it since Issue #1590 (ruling of the kotlin-tech-lead, 2026-12-08: a Kotlin value
 * in `:core` `commonMain`, not a resource): [PlannedEntries.of] turns the train list and an
 * [ArrivalDisturbance] into the planned entries a `ShuntingLoop` runs. The data test
 * (`PrahaPeakTimetableDataTest`, `:core` `commonTest`) runs on the JVM and on `linuxX64` and pins
 * [REVISION] to the train list and the level lists.
 */
object PrahaPeakTimetable {
	/**
	 * Revision of the train list and its named [Level]s (Issue #1590; Issue #1643: one revision covers the rows and
	 * the levels). Whoever changes a train or the train list of a level bumps it, together with the fingerprint
	 * `PrahaPeakTimetableDataTest` pins, so a revision always names one train list and one set of levels.
	 */
	const val REVISION: Int = 2

	/** Length of every train in meters (simplification: one train length). */
	const val TRAIN_LENGTH: Double = 40.0

	/** Seconds per timetable minute. */
	const val SECONDS_PER_MINUTE: Double = 60.0

	/** Length of the timetable window in seconds: one hour, 07:00-08:00. */
	const val WINDOW_SECONDS: Double = 3600.0

	/** Lower bound of the target train count per hour (estimate; scaled by the track-count ratio). */
	const val TARGET_TRAINS_PER_HOUR_MIN: Int = 20

	/** Upper bound of the target train count per hour (estimate; scaled by the track-count ratio). */
	const val TARGET_TRAINS_PER_HOUR_MAX: Int = 27

	/**
	 * Minimum time between one train leaving a planned station track and the next train arriving on
	 * it, in minutes: the reoccupation time of a platform track (estimate, domain practice). The
	 * departure counts the dwell from the entry InOut, so the gap also covers the run-in time.
	 */
	const val MIN_TRACK_REUSE_GAP_MINUTES: Int = 3

	/** Minimum dwell of a through Os/Sp train in seconds (estimate, domain practice; Issue #1590). */
	const val MIN_DWELL_THROUGH_OS_SP_SECONDS: Double = 30.0

	/** Minimum dwell of a through R or Ex/EC train in seconds (estimate, domain practice; Issue #1590). */
	const val MIN_DWELL_THROUGH_LONG_DISTANCE_SECONDS: Double = 120.0

	/** Minimum dwell of a turnaround in seconds (estimate, domain practice; Issue #1590). */
	const val MIN_DWELL_TURNAROUND_SECONDS: Double = 600.0

	/** The longest planned dwell of the train list in seconds: the term of the idle bound (Issue #1590). */
	val longestPlannedDwellSeconds: Double get() = trains.maxOf { it.dwellSeconds }

	/** Lower bound of the trains present at once (estimate; scaled by the track-count ratio). */
	const val TARGET_PRESENT_AT_ONCE_MIN: Int = 5

	/** Upper bound of the trains present at once (estimate; scaled by the track-count ratio). */
	const val TARGET_PRESENT_AT_ONCE_MAX: Int = 7

	/** North InOuts of the Praha model (orientation `false`). */
	const val N_LIB_1: String = "N-Lib-1"
	const val N_LIB_2: String = "N-Lib-2"
	const val N_VYS_1: String = "N-Vys-1"
	const val N_VYS_2: String = "N-Vys-2"

	/** North bypass InOut: no real counterpart verified, marked fictional; unused by this timetable. */
	const val N_BYPASS: String = "N-Bypass"

	/** South InOuts of the Praha model (orientation `true`). */
	const val S_VIN_1: String = "S-Vin-1"
	const val S_VIN_2: String = "S-Vin-2"
	const val S_VRS_1: String = "S-Vrs-1"
	const val S_VRS_2: String = "S-Vrs-2"
	const val S_VRS_3: String = "S-Vrs-3"

	/** South bypass InOut: no real counterpart, fictional; unused by this timetable. */
	const val S_BYPASS: String = "S-Bypass"

	/**
	 * The station tracks without a platform (Issue #1644): `k9`, the bypass station track, is a `Station` platform-track
	 * name but has no platform edge. The plan of `trainPlanOf` carries it; no train of this timetable plans it.
	 */
	val NO_PLATFORM_STATION_TRACKS: Set<String> = setOf("k9")

	/** Train category as the public timetable states it. */
	enum class Category {
		/** Long-distance: Ex, EC. */
		EX_EC,

		/** Fast regional: R. */
		R,

		/** Regional: Os, Sp. */
		OS_SP
	}

	/** What the real train does at Praha hl.n. */
	enum class Kind {
		/** Runs through the station from one side to the other. */
		THROUGH,

		/**
		 * Really terminates (or reverses) and leaves from the side it came from. `ShuntingLoop` pairs
		 * only opposite sides, so it is modelled as a through train with an exit on the opposite side;
		 * it keeps its planned station track (Issue #1495 covers real turnarounds).
		 */
		TURNAROUND
	}

	/** Where a train's time comes from. */
	enum class TimeBasis {
		/** The entry time is an arrival at Praha hl.n. read from PID booklet 221 (trains from Vršovice). */
		ARRIVAL_SOURCED,

		/**
		 * PID booklet 221 gives the departure from Praha hl.n. (southbound, towards Strančice/Benešov):
		 * [PlannedTrain.departureMinute] is that sourced time, and the entry time is that departure
		 * minus the dwell, an estimate.
		 */
		DEPARTURE_SOURCED,

		/** Not read from a timetable: a clock-face offset chosen to spread the arrivals (estimate). */
		ESTIMATE
	}

	/**
	 * One planned train.
	 *
	 * @property number running number within this timetable, 1-based
	 * @property line the public line or train family it stands for, for example `S9` or `R16`
	 * @property arrivalMinute planned arrival at the entry InOut, minutes after 07:00
	 * @property dwellMinutes planned standing time on [plannedTrack] in minutes
	 * @property entry entry InOut name
	 * @property exit exit InOut name; for a [Kind.TURNAROUND] the modelled opposite-side exit
	 * @property plannedTrack planned station track, a `Station` platform-track name
	 * @property timeBasis which of the train's times is read from PID booklet 221, if any: the
	 *   arrival ([TimeBasis.ARRIVAL_SOURCED]), the departure with an estimated entry time
	 *   ([TimeBasis.DEPARTURE_SOURCED]), or none ([TimeBasis.ESTIMATE])
	 */
	data class PlannedTrain(
		val number: Int,
		val line: String,
		val category: Category,
		val kind: Kind,
		val arrivalMinute: Int,
		val dwellMinutes: Int,
		val entry: String,
		val exit: String,
		val plannedTrack: String,
		val timeBasis: TimeBasis,
		val length: Double = TRAIN_LENGTH
	) {
		/** Planned arrival at the entry InOut, simulation seconds after 07:00. */
		val arrivalSecond: Double get() = arrivalMinute * SECONDS_PER_MINUTE

		/** Planned standing time on [plannedTrack] in seconds. */
		val dwellSeconds: Double get() = dwellMinutes * SECONDS_PER_MINUTE

		/** Planned departure from [plannedTrack], minutes after 07:00. */
		val departureMinute: Int get() = arrivalMinute + dwellMinutes

		/** Planned departure from [plannedTrack], seconds after 07:00. */
		val departureSecond: Double get() = arrivalSecond + dwellSeconds

		/**
		 * The shortest stand on the station track in seconds (Issue #1590; ruling of the railway-civil-engineer
		 * with the traffic-simulation-expert, 2026-12-08; estimate, domain practice): [MIN_DWELL_THROUGH_OS_SP_SECONDS]
		 * for a through Os/Sp, [MIN_DWELL_THROUGH_LONG_DISTANCE_SECONDS] for a through R or Ex/EC,
		 * [MIN_DWELL_TURNAROUND_SECONDS] for a turnaround. Section 3 of `docs/PRAHA_PEAK_TIMETABLE.md` holds the row.
		 */
		val minimumDwellSeconds: Double
			get() =
				when {
					kind == Kind.TURNAROUND -> MIN_DWELL_TURNAROUND_SECONDS
					category == Category.OS_SP -> MIN_DWELL_THROUGH_OS_SP_SECONDS
					else -> MIN_DWELL_THROUGH_LONG_DISTANCE_SECONDS
				}

		/** This train as a [MultiTrainLoop.TrainSpec] (entry, exit, arrival time, length). */
		fun toTrainSpec(): MultiTrainLoop.TrainSpec = MultiTrainLoop.TrainSpec(entry, exit, arrivalSecond, length)
	}

	/**
	 * Every train of the peak hour, in [PlannedTrain.number] order: 10 through trains (1-10) and 14
	 * real turnarounds modelled as through trains (11-24). The north side follows the line mapping of
	 * the document: `N-Lib` is the Libeň tunnel (Kolín corridor, S7 towards Český Brod), `N-Vys` the
	 * Holešovice/Vysočany tunnel (S9, S2, R20, R21, EC via Děčín); south `S-Vin` is Vinohrady
	 * tunnel I towards Smíchov (S7, R16, R26), `S-Vrs` tunnels II/III towards Vršovice (S9, S8, R17,
	 * R49).
	 */
	val trains: List<PlannedTrain> =
		listOf(
			PlannedTrain(1, "S9", Category.OS_SP, Kind.THROUGH, 0, 1, N_VYS_1, S_VRS_1, "k5", TimeBasis.DEPARTURE_SOURCED),
			PlannedTrain(2, "S9", Category.OS_SP, Kind.THROUGH, 5, 2, S_VRS_1, N_VYS_1, "k5", TimeBasis.ARRIVAL_SOURCED),
			PlannedTrain(3, "S9", Category.OS_SP, Kind.THROUGH, 19, 2, N_VYS_1, S_VRS_2, "k5", TimeBasis.DEPARTURE_SOURCED),
			PlannedTrain(4, "S9", Category.OS_SP, Kind.THROUGH, 25, 2, S_VRS_2, N_VYS_1, "k5", TimeBasis.ARRIVAL_SOURCED),
			PlannedTrain(5, "S9", Category.OS_SP, Kind.THROUGH, 29, 2, N_VYS_2, S_VRS_1, "k7", TimeBasis.DEPARTURE_SOURCED),
			PlannedTrain(6, "S9", Category.OS_SP, Kind.THROUGH, 49, 2, N_VYS_1, S_VRS_2, "k6", TimeBasis.DEPARTURE_SOURCED),
			PlannedTrain(7, "S9", Category.OS_SP, Kind.THROUGH, 55, 2, S_VRS_1, N_VYS_2, "k8", TimeBasis.ARRIVAL_SOURCED),
			PlannedTrain(8, "S7", Category.OS_SP, Kind.THROUGH, 12, 3, S_VIN_2, N_LIB_2, "k4", TimeBasis.ESTIMATE),
			PlannedTrain(9, "S7", Category.OS_SP, Kind.THROUGH, 42, 3, N_LIB_1, S_VIN_1, "k1", TimeBasis.ESTIMATE),
			PlannedTrain(10, "R49", Category.R, Kind.THROUGH, 42, 4, N_LIB_2, S_VRS_3, "k4", TimeBasis.DEPARTURE_SOURCED),
			PlannedTrain(11, "R49", Category.R, Kind.TURNAROUND, 38, 20, S_VRS_3, N_VYS_1, "k5", TimeBasis.ARRIVAL_SOURCED),
			PlannedTrain(12, "S8", Category.OS_SP, Kind.TURNAROUND, 40, 15, S_VRS_2, N_VYS_2, "k7", TimeBasis.ARRIVAL_SOURCED),
			PlannedTrain(13, "R16", Category.R, Kind.TURNAROUND, 10, 20, S_VIN_1, N_LIB_2, "k3", TimeBasis.ESTIMATE),
			PlannedTrain(14, "R26", Category.R, Kind.TURNAROUND, 48, 20, S_VIN_2, N_LIB_1, "k1", TimeBasis.ESTIMATE),
			PlannedTrain(15, "R17", Category.R, Kind.TURNAROUND, 18, 20, S_VRS_1, N_LIB_2, "k4", TimeBasis.ESTIMATE),
			PlannedTrain(16, "R20", Category.R, Kind.TURNAROUND, 2, 20, N_VYS_1, S_VRS_3, "k6", TimeBasis.ESTIMATE),
			PlannedTrain(17, "EC", Category.EX_EC, Kind.TURNAROUND, 22, 20, N_VYS_2, S_VRS_2, "k8", TimeBasis.ESTIMATE),
			PlannedTrain(18, "R19", Category.R, Kind.TURNAROUND, 13, 25, N_LIB_1, S_VIN_1, "k1", TimeBasis.ESTIMATE),
			PlannedTrain(19, "R18", Category.R, Kind.TURNAROUND, 35, 25, N_LIB_2, S_VIN_1, "k3", TimeBasis.ESTIMATE),
			PlannedTrain(20, "R10", Category.R, Kind.TURNAROUND, 48, 20, N_LIB_1, S_VIN_1, "k2", TimeBasis.ESTIMATE),
			PlannedTrain(21, "R9", Category.R, Kind.TURNAROUND, 28, 15, N_LIB_1, S_VIN_1, "k2", TimeBasis.ESTIMATE),
			PlannedTrain(22, "S2", Category.OS_SP, Kind.TURNAROUND, 8, 15, N_VYS_2, S_VRS_1, "k7", TimeBasis.ESTIMATE),
			PlannedTrain(23, "R41", Category.R, Kind.TURNAROUND, 55, 15, N_LIB_2, S_VIN_2, "k4", TimeBasis.ESTIMATE),
			PlannedTrain(24, "R21", Category.R, Kind.TURNAROUND, 26, 20, N_VYS_1, S_VRS_3, "k6", TimeBasis.ESTIMATE)
		)

	/**
	 * A named traffic level of the timetable (Issue #1643; owner ruling R46): a subset of [trains], by train number,
	 * over the same rows. No planned time, InOut, station track, category or dwell differs from the peak; the arrival
	 * disturbance of a level is drawn as for the peak ([PlannedEntries.ofLevel]).
	 *
	 * @property trainNumbers the [PlannedTrain.number]s of the level; `null` for every train
	 */
	enum class Level(
		private val numbers: Set<Int>?
	) {
		/** The full peak hour: all 24 trains. */
		PEAK(null),

		/**
		 * The level directly below the peak (Issue #1643; R46; since the owner decision of 2026-12-12 the thinner
		 * timetable of R12 and the exit level of #1593 and #1448): the ten trains with a sourced time (1-7, 10, 11,
		 * 12), both S7 trains (8, 9) and four estimate turnarounds (13, 16, 18, 23), the list of the
		 * railway-civil-engineer. Every entry InOut of the peak keeps an entry (9 from the north, 7 from the south),
		 * at most 4 trains are present at once, and `k2` and `k9` are unused.
		 */
		LEVEL_16(setOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 18, 23));

		/** The train numbers of the level. */
		val trainNumbers: Set<Int> get() = numbers ?: trains.map { it.number }.toSet()

		/** The rows of the level, in [PlannedTrain.number] order. */
		val trains: List<PlannedTrain> get() = PrahaPeakTimetable.trains.filter { numbers == null || it.number in numbers }

		/** The longest planned dwell of the level in seconds: the term of its idle bound. */
		val longestPlannedDwellSeconds: Double get() = trains.maxOf { it.dwellSeconds }
	}

	/** The trains as [MultiTrainLoop.TrainSpec]s in arrival order. */
	fun trainSpecs(): List<MultiTrainLoop.TrainSpec> = trains.sortedBy { it.arrivalSecond }.map { it.toTrainSpec() }
}
