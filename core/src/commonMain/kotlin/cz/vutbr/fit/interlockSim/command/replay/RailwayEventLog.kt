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

import cz.ksimulantenbande.kdisco.Process
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.context.navigation.onReservationExpired
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import cz.vutbr.fit.interlockSim.util.cellsOfType
import cz.vutbr.fit.interlockSim.util.sectionIdsOf

/**
 * The kinds of the canonical railway events a replay compares (Issue #1482).
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
enum class RailwayEventKind {
	/** A train was admitted to the network. */
	ENTER,

	/** A train's front reached an InOut and left the network; the element is the InOut. */
	EXIT,

	/** A block was reserved for a train. */
	RESERVE,

	/** A block reservation of a train was released. */
	RELEASE,

	/** The kernel's expiry withdrew a train's holding; the result is the expiry kind. */
	EXPIRY,

	/** A train occupied a track section (a track-section transition). */
	SECTION_ENTER,

	/** A track section became free (a track-section transition). */
	SECTION_CLEAR,

	/** A signal changed its aspect; the result is the new aspect. */
	SIGNAL,

	/** A switch moved; the result is the new position. */
	SWITCH,

	/** A low-level command was carried out at its drain; the result is what came of it. */
	COMMIT,

	/** A low-level command was refused at its drain; the result is the typed reason (the denial code). */
	DENY
}

/**
 * One canonical railway event (Issue #1482): `(simTime, kind, train, element, result)`. [train] is the train's
 * generation ordinal (`T1` is the first train generated in the run), never the process-wide name, and empty
 * for an event of no train. [simTime] is compared exactly: a replay runs the same build on the same platform.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class RailwayEvent(
	val simTime: Double,
	val kind: RailwayEventKind,
	val train: String,
	val element: String,
	val result: String
)

/**
 * A train that left the network: its generation ordinal name, the InOut and the time.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class TrainExit(
	val train: String,
	val inOut: String,
	val simTime: Double
)

/**
 * An immutable copy of a [RailwayEventLog] (Issue #1482, fix round 1): what the log held when it was frozen, safe
 * to read on any thread.
 *
 * @property events the canonical events, in recording order
 * @property trains the process-wide names of the trains generated, in generation order
 * @property authorCounters the commits per author name, in first-commit order
 * @since Issue #1482 (Goal 9B SP5.9)
 */
data class RailwayLogSnapshot(
	val events: List<RailwayEvent>,
	val trains: List<String>,
	val authorCounters: Map<String, Long>
) {
	private val ordinals: Map<String, Int> = trains.withIndex().associate { (index, name) -> name to index + 1 }

	/** The ordinal name (`T<n>`) of the train [name], or `?<name>` for a train never queued. */
	fun ordinalName(name: String): String = ordinals[name]?.let { "${RailwayEventLog.TRAIN_PREFIX}$it" } ?: "?$name"

	/** The trains that left the network, in exit order. */
	fun exits(): List<TrainExit> =
		events.filter { it.kind == RailwayEventKind.EXIT }.map { TrainExit(it.train, it.element, it.simTime) }
}

/**
 * The canonical railway event list of one run (Issue #1482), recorded on the simulation thread: entries and exits
 * ([TrainJourneyEvent]), block reservations, releases and track-section transitions ([BlockEvent]), expiries,
 * signal aspects, switch moves, and every commit or refusal at a drain ([onCommit], which the arm's drain
 * calls). Trains are numbered in generation order, the order of their `Queued` journey events.
 *
 * [attach] subscribes to the environment and must be called before `run()`. Not thread-safe: the simulation
 * thread writes, and a reader reads after the run.
 *
 * Wall times, latencies, tokens, run ids and LLM tick classes are not railway events and never recorded here.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class RailwayEventLog(
	private val env: SimulationEnvironment
) {
	private val recorded = mutableListOf<RailwayEvent>()
	private val ordinals = LinkedHashMap<String, Int>()
	private val namesByOrdinal = mutableListOf<String>()
	private val commitsByAuthor = LinkedHashMap<String, Long>()
	private val sectionIds: Map<DynamicTrackBlock, String> by lazy { sectionIdsOf(env) }

	/** Subscribes to the environment's events; call it once, before `run()`. */
	fun attach() {
		env.onTrainJourneyEvent(::onJourney)
		env.onBlockEvent(::onBlock)
		env.onReservationExpired { expired ->
			add(expired.time, RailwayEventKind.EXPIRY, train(expired.trainId), "", expired.kind.name)
		}
		val grid = env.getRailWayNetGrid()
		grid.cellsOfType<DynamicRailSemaphore>().forEach { semaphore ->
			semaphore.addPropertyChangeListener { event ->
				if (event.propertyName == SIGNAL_PROPERTY) {
					add(now(), RailwayEventKind.SIGNAL, "", semaphore.name, event.newValue.toString())
				}
			}
		}
		grid.cellsOfType<DynamicRailSwitch>().forEach { switch ->
			switch.addPropertyChangeListener { event ->
				if (event.propertyName == SWITCH_PROPERTY) {
					add(now(), RailwayEventKind.SWITCH, "", switch.name, event.newValue.toString())
				}
			}
		}
	}

	/** Records the drain's [commit]: [RailwayEventKind.DENY] with its typed reason, [RailwayEventKind.COMMIT] else. */
	fun onCommit(commit: CommandCommit) {
		val command = commit.command
		val author = command.author?.name ?: UNATTRIBUTED
		commitsByAuthor[author] = (commitsByAuthor[author] ?: 0L) + 1L
		val refusal = refusalCode(commit.result)
		add(
			now(),
			if (refusal == null) RailwayEventKind.COMMIT else RailwayEventKind.DENY,
			train(command.trainName()),
			command.elementName(::train),
			refusal ?: successOf(commit.result)
		)
	}

	/** The events so far, in recording order. */
	fun events(): List<RailwayEvent> = recorded.toList()

	/** The process-wide name of the train generated as number [ordinal] (1-based), or `null` before it was. */
	fun nameOf(ordinal: Int): String? = namesByOrdinal.getOrNull(ordinal - 1)

	/** The names of the trains generated so far, in generation order. */
	fun generatedTrains(): List<String> = ordinals.keys.toList()

	/** The ordinal name (`T<n>`) of the train [name], or `?<name>` for a train never queued. */
	fun ordinalName(name: String): String = ordinals[name]?.let { "$TRAIN_PREFIX$it" } ?: "?$name"

	/** The trains that left the network, in exit order. */
	fun exits(): List<TrainExit> =
		recorded.filter { it.kind == RailwayEventKind.EXIT }.map { TrainExit(it.train, it.element, it.simTime) }

	/** The commits per author name (`UNATTRIBUTED` for a command without one), in first-commit order. */
	fun commitsByAuthor(): Map<String, Long> = LinkedHashMap(commitsByAuthor)

	/**
	 * An immutable copy of what the log recorded so far (Issue #1482, fix round 1): read it on the thread that
	 * writes the log, at the run end, and hand the copy to any other thread.
	 */
	fun freeze(): RailwayLogSnapshot = RailwayLogSnapshot(events(), generatedTrains(), commitsByAuthor())

	/**
	 * Forgets everything recorded, the train numbering included, so the next run of the same environment starts a
	 * log of its own (Issue #1482, fix round 1). The subscriptions of [attach] stay. Call it on the thread that
	 * writes the log, between two runs.
	 */
	fun clear() {
		recorded.clear()
		ordinals.clear()
		namesByOrdinal.clear()
		commitsByAuthor.clear()
	}

	private fun onJourney(event: TrainJourneyEvent) {
		when (event) {
			is TrainJourneyEvent.Queued -> {
				ordinals.getOrPut(event.trainId) {
					namesByOrdinal += event.trainId
					namesByOrdinal.size
				}
			}

			is TrainJourneyEvent.Admitted -> {
				add(event.time, RailwayEventKind.ENTER, train(event.trainId), "", "")
			}

			is TrainJourneyEvent.Exited -> {
				add(event.time, RailwayEventKind.EXIT, train(event.trainId), event.actualExitInOut, "")
			}

			// Issue #1590: the planned stop is a state of the train, not a railway event of the canonical log.
			is TrainJourneyEvent.StoodOnStationTrack -> {
				Unit
			}
		}
	}

	private fun onBlock(event: BlockEvent) {
		when (event) {
			is BlockEvent.BlockReserved -> {
				add(event.time, RailwayEventKind.RESERVE, train(event.trainId), section(event.block), "")
			}

			is BlockEvent.BlockReleased -> {
				add(event.time, RailwayEventKind.RELEASE, train(event.trainId), section(event.block), "")
			}

			is BlockEvent.OccupancySet -> {
				add(event.time, RailwayEventKind.SECTION_ENTER, train(event.occupant.name), section(event.block), "")
			}

			is BlockEvent.OccupancyCleared -> {
				add(event.time, RailwayEventKind.SECTION_CLEAR, "", section(event.block), "")
			}

			else -> {
				Unit
			}
		}
	}

	private fun add(
		simTime: Double,
		kind: RailwayEventKind,
		train: String,
		element: String,
		result: String
	) {
		recorded += RailwayEvent(simTime, kind, train, element, result)
	}

	private fun train(name: String?): String = if (name.isNullOrEmpty()) "" else ordinalName(name)

	private fun section(block: DynamicTrackBlock): String = sectionIds[block] ?: block.staticRef.toString()

	private fun now(): Double = runCatching { Process.time() }.getOrNull() ?: NO_TIME

	companion object {
		/** The prefix of a train's ordinal name. */
		const val TRAIN_PREFIX: String = "T"

		/** The author key of a commit without an author. */
		const val UNATTRIBUTED: String = "UNATTRIBUTED"

		private const val SIGNAL_PROPERTY = "signal"
		private const val SWITCH_PROPERTY = "conf"
		private const val NO_TIME = -1.0

		/** The codes of a [CommitResult.NotCarried] that the arm reports as a denial ([refusalCode]). */
		private val NOT_CARRIED_DENIALS: Set<DenialCode> =
			setOf(DenialCode.PRECONDITION_CHANGED, DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET)

		/**
		 * The typed reason of a refused [result], or `null` when it was carried out.
		 *
		 * A [CommitResult.NotCarried] is a refusal when the arm reports it as a denial, so the stream's refused and
		 * partial cycles count it as the run's denials do: a reroute's replacement the drain held back because its
		 * cancellation did not complete (`PRECONDITION_CHANGED`, Issue #1482, fix round 1), and a duplicate route the
		 * applier skipped at the drain (`ROUTE_ALREADY_HELD_TO_SAME_TARGET`, Issue #1572: not a command carried out,
		 * though its code is PRE_CHECK; ADR part 1 §3.2, amendment of 2026-12-08). A mode gate drop is not a denial
		 * (ADR part 1 §3.2) and keeps its result word.
		 */
		fun refusalCode(result: CommitResult): String? =
			when (result) {
				is CommitResult.Refused -> {
					result.denial.code.name
				}

				is CommitResult.NotCarried -> {
					result.denial.code
						.takeIf { it in NOT_CARRIED_DENIALS }
						?.name
				}

				is CommitResult.RouteRequested -> {
					(result.result as? RouteRequestResult.Denied)?.denial?.code?.name
				}

				is CommitResult.RouteReleased -> {
					result.release.refused
						?.code
						?.name
				}

				// Ruling E3 on #1484: an emergency stop of an entered route keeps the refused release as its code.
				is CommitResult.EmergencyStopped -> {
					result.releaseDenial.code.name
				}

				else -> {
					null
				}
			}

		/** What came of a carried-out [result], as a result word. */
		fun successOf(result: CommitResult): String =
			when (result) {
				is CommitResult.RouteRequested -> result.result::class.simpleName ?: "RouteRequested"
				is CommitResult.RouteReleased -> if (result.release.anyReleased) "RELEASED" else "NOTHING_RELEASED"
				else -> result::class.simpleName ?: "Done"
			}
	}
}

/** The train a low-level command names, or `null` for one that names a route or a switch. */
internal fun LowLevelCommand.trainName(): String? =
	when (this) {
		is LowLevelCommand.SetRoute -> train

		is LowLevelCommand.ReleaseTrainRoutes -> train

		is LowLevelCommand.RequestTrainRoute -> train

		is LowLevelCommand.AdmitTrain -> train

		is LowLevelCommand.Hold -> train

		is LowLevelCommand.ReleaseHold -> train

		is LowLevelCommand.EmergencyHold -> train

		is LowLevelCommand.ReleaseRoute,
		is LowLevelCommand.RenewRoute,
		is LowLevelCommand.SetSwitch,
		is LowLevelCommand.EmergencyCancel -> null
	}

/** The element a low-level command acts on: its target, its route, its switch, or its hold release. */
internal fun LowLevelCommand.elementName(train: (String) -> String): String =
	when (this) {
		is LowLevelCommand.SetRoute -> "$fromName>$toName"

		is LowLevelCommand.RequestTrainRoute -> "$fromName>$toName"

		is LowLevelCommand.ReleaseRoute -> routeId

		is LowLevelCommand.RenewRoute -> routeId

		is LowLevelCommand.EmergencyCancel -> routeId

		is LowLevelCommand.SetSwitch -> "$switchName=${conf.name}"

		is LowLevelCommand.Hold -> release.describe(train)

		is LowLevelCommand.ReleaseTrainRoutes,
		is LowLevelCommand.AdmitTrain,
		is LowLevelCommand.ReleaseHold,
		is LowLevelCommand.EmergencyHold -> ""
	}

private fun HoldRelease.describe(train: (String) -> String): String =
	when (this) {
		is HoldRelease.AfterTrainClears -> "after ${train(trainId)} clears $clearOfName"
		is HoldRelease.AtSimTime -> "at $simTime"
		HoldRelease.OnRelease -> "on release"
	}
