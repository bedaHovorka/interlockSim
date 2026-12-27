/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.replay

import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.sim.Generator
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import cz.vutbr.fit.interlockSim.util.BuildIdentity
import cz.vutbr.fit.interlockSim.util.DEVELOPMENT_BUILD

/**
 * What a recording must share with the running build before it can be replayed (Issue #1482, R8): a replay
 * runs the same build on the same platform, so `simTime` is compared exactly. [firstMismatch] checks every
 * field against the running build before the replay starts; a mismatch refuses the replay and nothing is
 * compared. The [build] and [platform] fields pin the build and the platform themselves.
 *
 * [schemaVersion] is the run JSON schema, not a version of the stream format: a run JSON schema after 22 refuses
 * every schema-22 recording, deliberately. Schema 23 (Issue #1572) changed what a recording means: a duplicate route
 * the applier skipped is recorded under `ROUTE_ALREADY_HELD_TO_SAME_TARGET`, not the old `NotCarried` word, so a
 * schema-22 recording is refused here and must be recorded again; there is no migration. Schema 24 (Issue #1484)
 * added the emergency channel to the stream (P and the parentless `EMERGENCY_SYSTEM` command): a schema-23 recording is
 * refused the same way. Schema 25 (Issue #1590) added the planned stops to the run record; a schema-24 recording is
 * refused the same way. Schema 26 (Issue #1587) added the declared model profile's values; a schema-25 recording is
 * refused the same way.
 * Schema 36 (Issue #1645) added the entry attempts per train and the cap hits; a schema-26 recording
 * is refused the same way.
 * Schema 37 (Issue #1641) added the traffic identity (`trafficSeed`, `timetableRevision`,
 * `timetableLevel`, `disturbanceRange`); a schema-36 recording is refused the same way.
 * Schema 38 (Issue #1640) added the capacity per through route the trains used; a schema-37 recording
 * is refused the same way.
 * Schema 39 (Issue #1589, renumbered from the provisional 27 by the chain-Y join) added the route renewal figures; a
 * schema-38 recording is refused the same way.
 * Schema 40 (Issue #1627, renumbered from the provisional 28 by the chain-Y join) added the refused-entry waits; a
 * schema-39 recording is refused the same way.
 * Schema 53 (Issue #1616) added the R40 count and nothing else, so a schema-52 recording is NOT refused:
 * the replay comparison takes its missing count as not recorded (`ReplayComparator`). Schema 54 (Issue #1714) added
 * only run-JSON counters the replay does not compare, so a schema-53 (or 52) recording is not refused either.
 * Schema 55 (Issue #1729) added only the operator row counts, so a schema-54 recording is accepted too. Schema 56
 * (Issue #1823) added only the Java runtime version, so a schema-55 recording is accepted too; the replay does not
 * compare that version.
 * [RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION] is the oldest schema accepted; every older schema is
 * refused, and a later bump that changes what a recording means moves that constant up to the running schema.
 *
 * @property schemaVersion the run JSON schema the recording was written with
 * @property kdiscoVersion the kDisco engine version ([KDISCO_VERSION])
 * @property seed the seed of the train generator's random stream
 * @property dtMax `Generator.DT_MAX`, the integration step bound of the train physics
 * @property networkFileHash the hash of the network XML text ([networkFileHash])
 * @property controlStepSimSeconds the control step, in simulated seconds (the tick period of the drain)
 * @property stalenessBound K, the staleness bound in control steps (`LowLevelDrain.STALENESS_BOUND_STEPS`)
 * @property build the build that made the recording ([BuildIdentity.build]): the packaged jar's version and git
 *   commit, or `development` for a run from the build tree (Issue #1482, fix round 1). The pin is exact only for a
 *   pinned build ([isPinnedBuild]); an unpinned one is not refused, but its "different" verdict is caveated.
 * @property platform the platform that made the recording ([BuildIdentity.platform]): JVM or native, operating system
 *   and architecture (Issue #1482, fix round 1)
 * @property idleBoundSimSeconds the effective idle bound of the run watchdog's idle-work trigger, in simulated
 *   seconds: the result of [IdleWorkWatchdog.boundFor], which the replay arms again (Issue #1575). `null` for a
 *   recording that did not store one: it compares as [UNRECORDED], which no running build has, so its replay is
 *   refused.
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class ReplayHeader(
	val schemaVersion: Int,
	val kdiscoVersion: String,
	val seed: Long,
	val dtMax: Double,
	val networkFileHash: String,
	val controlStepSimSeconds: Double,
	val stalenessBound: Int,
	val build: String,
	val platform: String,
	val idleBoundSimSeconds: Double?
) {
	/**
	 * The simulated time at which control step [tick] fires: (tick - 1) * [controlStepSimSeconds] (Issue #1800).
	 * Ticks start at 1 at t = 0 (`ShuntingLoop.iteration`, pinned by `ShuntingLoopControlPeriodTest`).
	 */
	fun tickSimTime(tick: Long): Double = (tick - 1) * controlStepSimSeconds

	/**
	 * The first field in which this recorded header differs from [running], the header of the running build,
	 * or `null` when every field is equal.
	 */
	fun firstMismatch(running: ReplayHeader): HeaderMismatch? =
		listOf(
			Triple(
				FIELD_SCHEMA_VERSION,
				schemaVersion,
				if (acceptsOlderSchema(running)) schemaVersion else running.schemaVersion
			),
			Triple(FIELD_BUILD, build, running.build),
			Triple(FIELD_PLATFORM, platform, running.platform),
			Triple(FIELD_KDISCO_VERSION, kdiscoVersion, running.kdiscoVersion),
			Triple(FIELD_SEED, seed, running.seed),
			Triple(FIELD_DT_MAX, dtMax, running.dtMax),
			Triple(FIELD_NETWORK_FILE_HASH, networkFileHash, running.networkFileHash),
			Triple(FIELD_CONTROL_STEP, controlStepSimSeconds, running.controlStepSimSeconds),
			Triple(FIELD_STALENESS_BOUND, stalenessBound, running.stalenessBound),
			Triple(FIELD_IDLE_BOUND, idleBoundText(), running.idleBoundText())
		).firstOrNull { (_, recorded, current) -> recorded != current }
			?.let { (field, recorded, current) -> HeaderMismatch(field, recorded.toString(), current.toString()) }

	/**
	 * Whether this recording's schema is an older schema a replay under [running]'s schema accepts (Issues #1616,
	 * #1714): from [RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION] up to, not including, the running
	 * [RunRecordJsonWriter.SCHEMA_VERSION].
	 */
	private fun acceptsOlderSchema(running: ReplayHeader): Boolean =
		running.schemaVersion == RunRecordJsonWriter.SCHEMA_VERSION &&
			schemaVersion in RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION until RunRecordJsonWriter.SCHEMA_VERSION

	/**
	 * The recorded idle bound as text, [UNRECORDED] when the recording did not store one. The text comparison
	 * holds because [Double.toString] round-trips (Java 21 shortest representation) and the bound is validated
	 * to be finite and positive: equal text means an equal bound, and different bounds never share text.
	 */
	private fun idleBoundText(): String = if (idleBoundSimSeconds == null) UNRECORDED else idleBoundSimSeconds.toString()

	companion object {
		/** The field name of [schemaVersion] in a [HeaderMismatch]. */
		const val FIELD_SCHEMA_VERSION: String = "schemaVersion"

		/** The field name of [build]. */
		const val FIELD_BUILD: String = "build"

		/** The field name of [platform]. */
		const val FIELD_PLATFORM: String = "platform"

		/** The field name of [kdiscoVersion]. */
		const val FIELD_KDISCO_VERSION: String = "kdiscoVersion"

		/** The field name of [seed]. */
		const val FIELD_SEED: String = "seed"

		/** The field name of [dtMax]: the constant it repeats. */
		const val FIELD_DT_MAX: String = "Generator.DT_MAX"

		/** The field name of [networkFileHash]. */
		const val FIELD_NETWORK_FILE_HASH: String = "networkFileHash"

		/** The field name of [controlStepSimSeconds]. */
		const val FIELD_CONTROL_STEP: String = "controlStepSimSeconds"

		/** The field name of [stalenessBound]. */
		const val FIELD_STALENESS_BOUND: String = "K"

		/** The field name of [idleBoundSimSeconds]. */
		const val FIELD_IDLE_BOUND: String = "idleBoundSimSeconds"

		/** The value of a pin that a recording did not store; no running build has it. */
		const val UNRECORDED: String = "unrecorded"

		/**
		 * Whether [build] names one exact code base (Issue #1482, fix round 2): a jar built from a clean git checkout
		 * or with `-PbuildCommit`. [DEVELOPMENT_BUILD] (the build tree), a commit that is `unknown` or `?` (no git, no
		 * manifest attribute) and a `dirty` tree are unpinned: equal identities may then stand for different code.
		 */
		fun isPinnedBuild(build: String): Boolean =
			build != DEVELOPMENT_BUILD && UNPINNED_BUILD_SUFFIXES.none { build.endsWith(it) }

		private val UNPINNED_BUILD_SUFFIXES = listOf("+unknown", "+?", "+dirty")

		/** The English line a "different" verdict of an unpinned build ([isPinnedBuild]) adds. */
		const val UNPINNED_BUILD_CAVEAT: String =
			"The build identity is not pinned, so a difference may come from different code, not from the command stream"

		/**
		 * The control step of `ShuntingLoop.iteration`, in simulated seconds: two `hold(1.0)` per iteration
		 * (`ShuntingLoopControlPeriodTest`; `ReplayHeaderMismatchTest` measures it on a real run).
		 */
		const val CONTROL_STEP_SIM_SECONDS: Double = 2.0

		/**
		 * The header of the running build for a run with generator [seed] on the network [networkXml] whose idle-work
		 * trigger is armed with the effective bound [idleBoundSimSeconds] ([IdleWorkWatchdog.boundFor]).
		 */
		fun running(
			seed: Long,
			networkXml: String,
			idleBoundSimSeconds: Double
		): ReplayHeader =
			ReplayHeader(
				schemaVersion = RunRecordJsonWriter.SCHEMA_VERSION,
				kdiscoVersion = KDISCO_VERSION,
				seed = seed,
				dtMax = Generator.DT_MAX,
				networkFileHash = networkFileHash(networkXml),
				controlStepSimSeconds = CONTROL_STEP_SIM_SECONDS,
				stalenessBound = LowLevelDrain.STALENESS_BOUND_STEPS,
				build = BuildIdentity.build,
				platform = BuildIdentity.platform,
				idleBoundSimSeconds = idleBoundSimSeconds
			)

		private const val FNV_OFFSET_BASIS: ULong = 0xcbf29ce484222325UL
		private const val FNV_PRIME: ULong = 0x100000001b3UL
		private const val HEX_DIGITS: Int = 16
		private const val BYTE_MASK: Int = 0xFF

		/**
		 * The hash of the network XML text [xml]: 64-bit FNV-1a over its UTF-8 bytes, `fnv1a64:` and 16 hex
		 * digits. It identifies the file a recording ran on; it is not a security hash.
		 */
		fun networkFileHash(xml: String): String {
			var hash = FNV_OFFSET_BASIS
			for (byte in xml.encodeToByteArray()) {
				hash = (hash xor (byte.toInt() and BYTE_MASK).toULong()) * FNV_PRIME
			}
			return "fnv1a64:" + hash.toString(HEX_DIGITS).padStart(HEX_DIGITS, '0')
		}
	}
}

/**
 * A recorded header field that differs from the running build: the replay is refused and nothing is compared.
 *
 * @property field the field name, for example `Generator.DT_MAX`
 * @property recorded the value in the recording
 * @property running the value of the running build
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class HeaderMismatch(
	val field: String,
	val recorded: String,
	val running: String
) {
	/** The English refusal message; it names the field. */
	val message: String =
		"Replay refused: the recording's $field is $recorded but the running build has $running; " +
			"nothing was compared"
}
