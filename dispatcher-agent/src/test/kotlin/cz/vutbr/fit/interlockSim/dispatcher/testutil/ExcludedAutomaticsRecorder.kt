/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.testutil

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.ConflictingRoutesView
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.TrainJourneyEvent
import cz.vutbr.fit.interlockSim.sim.events.BlockEventListener
import cz.vutbr.fit.interlockSim.sim.onTrainJourneyEvent
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.sim.events.BlockEvent as AnimBlockEvent

/** The excluded automatics E1–E9 of ADR part 1b §1b.3. */
enum class ExcludedRow {
	/** Release on passage: the tail left a block. */
	E1,

	/** Release at train exit: `SimulationEnvironment.releaseTrainReservations`. */
	E2,

	/** A signal drops to STOP: passage or release. */
	E3,

	/** A switch claim goes with the release of the route it belongs to. */
	E4,

	/** A stale plain switch claim taken back by a reservation call. */
	E5,

	/** A route request that cannot be fully set is not set (rollback inside one call). */
	E6,

	/** A train moving again when its own hold ends. */
	E7,

	/** `ShuntingLoop.approveQueuedTrain` capacity refusal. */
	E8,

	/** The `InOutWorker` entry probe of an admitted train. */
	E9
}

/** The required predecessor of an excluded automatic (ADR part 1b §1b.6). */
sealed interface Predecessor {
	/** The LLM command of drain [cycleId], parent [parentSeq]: the command seq of an `LLM` action. */
	data class Command(
		val cycleId: Long,
		val parentSeq: Long,
		val kind: String,
		val train: String?
	) : Predecessor

	/** An earlier recorded excluded automatic that carries the grant forward (a passage, an entry probe). */
	data class Event(
		val id: Int
	) : Predecessor

	/**
	 * Two predecessors, both required (ADR part 1b §1b.3, E5: "that earlier release, and the reservation call that
	 * reclaims the claim"): the LLM [command] and the earlier chained [event].
	 */
	data class Both(
		val command: Command,
		val event: Event
	) : Predecessor
}

/**
 * One excluded automatic of the run.
 *
 * @property id its index in [ExcludedAutomaticsRecord.events]
 * @property subject what it acted on: a `sectionId`, a switch name, a signal name, a train or a route
 * @property predecessor the action it is chained to; `null` = no predecessor, which fails the proof
 * @property passage the passage event that carries the grant forward (E1, E3), or `null`
 */
data class ExcludedEvent(
	val id: Int,
	val row: ExcludedRow,
	val time: Double,
	val train: String?,
	val subject: String,
	val predecessor: Predecessor?,
	val passage: String? = null
)

/**
 * The record of the excluded automatics of one scripted run (Issue #1584, PR 2; ADR part 1b §1b.3, §1b.6, O2), and
 * every other check the SP6 proof reads from the same state diffs.
 *
 * @property events every E1–E9 event, in the order the recorder saw it
 * @property llmCommands every `LLM` command the drain carried out, as the predecessors it can name
 * @property unchained every state change the recorder could tie to no `LLM` command and no E-row: an automatic
 *   that acted without a predecessor (counted under `SAFETY_NET` by §1b.6), or the sweeper acting
 * @property e2OutsideRoute E2 releases of a section the train never stood on: a cancel, not a release at exit
 * @property residue an exited train that still held a section or a switch claim after its exit (O2)
 * @property tornDown the exited trains the residue check ran for, after their teardown
 * @property notEnforcedLive R40 (1): a not-enforced conflicting pair live at once after the drain of a control step
 * @property steps the control steps the R40 (1) assertion ran after
 */
class ExcludedAutomaticsRecord(
	val events: List<ExcludedEvent>,
	val llmCommands: Set<Predecessor.Command>,
	val unchained: List<String>,
	val e2OutsideRoute: List<String>,
	val residue: List<String>,
	val tornDown: Set<String>,
	val notEnforcedLive: List<String>,
	val steps: Long
) {
	/** The events of [row]. */
	fun eventsOf(row: ExcludedRow): List<ExcludedEvent> = events.filter { it.row == row }

	/**
	 * Clause 2 of §1b.6 judged on [commands] (default: the run's own `LLM` commands): one line per event that has no
	 * predecessor, names a command not in [commands], or names an event that is not an earlier chained event.
	 */
	fun chainViolations(commands: Set<Predecessor.Command> = llmCommands): List<String> {
		val chained = mutableSetOf<Int>()
		val violations = mutableListOf<String>()
		for (event in events) {
			val ok =
				when (val predecessor = event.predecessor) {
					null -> {
						false
					}

					is Predecessor.Command -> {
						predecessor in commands
					}

					is Predecessor.Event -> {
						predecessor.id < event.id && predecessor.id in chained
					}

					is Predecessor.Both -> {
						predecessor.command in commands && predecessor.event.id < event.id && predecessor.event.id in chained
					}
				}
			if (ok) chained += event.id else violations += "$event has no chained predecessor"
		}
		return violations
	}

	/** This record with [command] taken out of the `LLM` commands it may name (the negative case of the proof). */
	fun withoutCommand(command: Predecessor.Command): Set<Predecessor.Command> = llmCommands - command
}

/**
 * Records the excluded automatics of a scripted twin run (Issue #1584, PR 2, open point 1 of the issue).
 *
 * The source of every row is a public hook of `:core` and a state diff, so no event is added in `:core`:
 * - **The state** is the twin's own [DefaultNetworkPerceptionPort.captureSnapshot] on the simulation thread: the
 *   owner of every section (`BlockOccupancyReading`), the owner of every switch claim (`SwitchReading`) and every
 *   signal aspect (`SemaphoreReading`). It is captured at every hook below and diffed against the last capture.
 * - **The hooks** are the twin's [ScriptedStepObserver] phases (step start, every commit, apply end, sweep, step
 *   end) and the kernel's record-only events: `onBlockEvent` (reserved, released, occupancy set and cleared), the
 *   animation block events (`addBlockEventListener`, which name the separator a train passed) and
 *   `onTrainJourneyEvent` (the exit).
 *
 * A change seen inside the drain belongs to the command whose commit closes it; a change seen in the sweep belongs
 * to the sweeper; any other change happened in a train process and is judged by the hook that opened or closed the
 * interval it was seen in:
 * - **E1**: a section of train T freed with the passage of T's tail over it (an occupancy-cleared event of that
 *   section); predecessor: the grant of the section (the `SetRoute` or `RequestTrainRoute` seq, or the E9 event).
 * - **E2**: a section of T freed after T's exit with no passage; predecessor: its grant. The per-section check: T
 *   stood on it (a section of the route T travelled to its exit), else [ExcludedAutomaticsRecord.e2OutsideRoute].
 * - **E3**: a signal to STOP in a train process, with a train passing it (predecessor: the grant of the section the
 *   passing train entered) or a release, in the same interval, by the train the signal was cleared for (§1b.3: the
 *   release that freed its route; predecessor: that release event); inside a drain, the release command.
 * - **E4**: a switch claim of T dropped with a release (E1, E2) of T in the same interval.
 * - **E5**: a switch claim of another train dropped inside a reservation command; predecessors (§1b.3): an earlier
 *   release of the claim's owner and that command ([Predecessor.Both]).
 * - **E6**: a route request committed with a refusal (`RouteRequested` with `Denied`); predecessor: itself.
 * - **E7**: none: a `Hold` command is not supported by this recorder and is recorded as unchained.
 * - **E8**: an `AdmitTrain` commit after which the train is still not admitted; predecessor: that command.
 * - **E9**: the first sections an admitted train takes in a train process; predecessor: its `AdmitTrain`.
 *
 * After every control step (once the drain and the sweep are done) it also checks R40 (1) with [conflictingRoutes]
 * and, for every exited train no longer on the network, that it holds no section, no switch claim and no block in
 * `PathReservationRegistry` (O2: a FREE block reads as owned by nobody in the snapshot, the registry still knows).
 */
class ExcludedAutomaticsRecorder(
	private val context: DefaultSimulationContext,
	private val admitted: () -> Collection<String>,
	private val conflictingRoutes: ConflictingRoutesView
) : ScriptedStepObserver {
	private enum class Mode { PROCESS, APPLYING, SWEEPING }

	/** The state the recorder diffs. */
	private data class State(
		val time: Double,
		val sectionOwner: Map<String, String>,
		val switchOwner: Map<String, String>,
		val stopSignals: Set<String>,
		val signalOwner: Map<String, String>
	)

	/** One change between two captures. */
	private sealed interface Change {
		data class SectionFreed(
			val section: String,
			val train: String
		) : Change

		data class SectionTaken(
			val section: String,
			val train: String
		) : Change

		data class ClaimDropped(
			val switch: String,
			val train: String
		) : Change

		data class ClaimTaken(
			val switch: String,
			val train: String
		) : Change

		/** [owner]: the train the signal was cleared for before it dropped, `null` when none. */
		data class SignalStopped(
			val signal: String,
			val owner: String?
		) : Change

		data class SignalCleared(
			val signal: String
		) : Change
	}

	/** A hook the recorder captured at: a passage of a section, a passed signal, an exit, or a phase. */
	private sealed interface Hook {
		data class Passage(
			val section: String
		) : Hook

		data class SignalPassed(
			val signal: String,
			val train: String,
			val section: String?
		) : Hook

		data class Exit(
			val train: String
		) : Hook

		data object Other : Hook
	}

	private val port = DefaultNetworkPerceptionPort(env = context, activeTrains = { emptyList() })
	private val registry: PathReservationRegistry by lazy { context.scope.get<PathReservationRegistry>() }
	private var sectionByBlockId: Map<String, String> = emptyMap()
	private var mode = Mode.PROCESS
	private var previous: State? = null
	private var openingHook: Hook = Hook.Other
	private val applyBuffer = mutableListOf<Change>()

	private val events = mutableListOf<ExcludedEvent>()
	private val llmCommands = mutableSetOf<Predecessor.Command>()
	private val unchained = mutableListOf<String>()
	private val e2OutsideRoute = mutableListOf<String>()
	private val residue = mutableListOf<String>()
	private val notEnforcedLive = mutableListOf<String>()
	private var steps = 0L

	/** The grant of each (train, section): the command or E9 event that took it. */
	private val grants = mutableMapOf<Pair<String, String>, Predecessor>()

	/** The sections each train stood on. */
	private val entered = mutableMapOf<String, MutableSet<String>>()
	private val exited = mutableSetOf<String>()
	private val admissions = mutableMapOf<String, Predecessor.Command>()
	private val everHeld = mutableSetOf<String>()
	private val checkedAfterTeardown = mutableSetOf<String>()

	/** The last release (E1, E2) of each train: the release a switch claim of it goes with (E4). */
	private val lastRelease = mutableMapOf<String, ExcludedEvent>()

	/** Signals seen to drop to STOP in a train process, waiting for the passage hook of the same instant. */
	private val pendingStops = mutableListOf<Pair<String, Double>>()
	private val notEnforcedCrossings =
		conflictingRoutes.notEnforcedRows.flatMap { row ->
			row.crossings.map { Triple(row.pairKey, it.firstSectionId, it.secondSectionId) }
		}

	/** Subscribes to the kernel's hooks; call before `run()`. */
	fun attach(): ExcludedAutomaticsRecorder {
		context.onBlockEvent(::onKernelBlockEvent)
		context.addBlockEventListener(BlockEventListener(::onAnimationBlockEvent))
		context.onTrainJourneyEvent { event -> if (event is TrainJourneyEvent.Exited) hook(Hook.Exit(event.trainId)) }
		return this
	}

	/** The record so far; a signal drop still waiting for its passage hook counts as unchained. */
	fun record(): ExcludedAutomaticsRecord =
		ExcludedAutomaticsRecord(
			events.toList(),
			llmCommands.toSet(),
			unchained.toList() + pendingStops.map { (signal, time) -> "$time: signal $signal dropped to STOP, unexplained" },
			e2OutsideRoute.toList(),
			residue.toList(),
			checkedAfterTeardown.toSet(),
			notEnforcedLive.toList(),
			steps
		)

	private fun onKernelBlockEvent(event: BlockEvent) {
		when (event) {
			is BlockEvent.OccupancyCleared -> hook(sectionOf(event.block.let(BlockIdentity::stableBlockId))?.let(Hook::Passage))
			else -> hook(Hook.Other)
		}
	}

	private fun onAnimationBlockEvent(event: AnimBlockEvent) {
		when (event) {
			is AnimBlockEvent.OccupancyCleared -> {
				hook(sectionOf(BlockIdentity.stableBlockId(event.block))?.let(Hook::Passage))
			}

			is AnimBlockEvent.OccupancySet -> {
				val signal =
					when (val separator = event.entrySeparator) {
						is DynamicRailSemaphore -> separator.name
						is DynamicInOut -> separator.inSemaphore.name
						else -> null
					}
				val section = sectionOf(BlockIdentity.stableBlockId(event.block))
				hook(signal?.let { Hook.SignalPassed(it, event.occupant.name, section) })
			}
		}
	}

	private fun sectionOf(blockId: String): String? = sectionByBlockId[blockId]

	override fun onStepStart(tick: Long) {
		hook(Hook.Other)
		mode = Mode.APPLYING
	}

	override fun onCommit(commit: CommandCommit) {
		val command = commit.command
		val ref =
			Predecessor.Command(
				commit.cycleId,
				command.parentSeq,
				command::class.simpleName.orEmpty(),
				command.trainOrNull()
			)
		if (command.author == ActionAuthor.LLM) llmCommands += ref
		applyBuffer += diff()
		judgeCommit(commit, ref, applyBuffer.toList())
		applyBuffer.clear()
	}

	override fun onApplyEnd() {
		applyBuffer += diff()
		applyBuffer.forEach { unchained += "${time()}: $it inside the drain, after its last commit" }
		applyBuffer.clear()
		mode = Mode.PROCESS
	}

	override fun onSweepStart() {
		hook(Hook.Other)
		mode = Mode.SWEEPING
	}

	override fun onSweepEnd() {
		diff().forEach { unchained += "${time()}: the sweeper acted: $it" }
		mode = Mode.PROCESS
	}

	override fun onStepEnd(tick: Long) {
		hook(Hook.Other)
		steps++
		val state = checkNotNull(previous)
		checkNotEnforcedPairs(tick, state)
		checkResidue(state)
	}

	/** A hook in a train process: capture, judge the interval it closes, and open the next with [hook]. */
	private fun hook(hook: Hook?) {
		val hookOrOther = hook ?: Hook.Other
		if (hookOrOther is Hook.Exit) exited += hookOrOther.train
		resolvePendingStops(hookOrOther)
		when (mode) {
			Mode.PROCESS -> judgeProcess(diff(), setOf(openingHook, hookOrOther))
			Mode.APPLYING -> applyBuffer += diff()
			Mode.SWEEPING -> diff().forEach { unchained += "${time()}: the sweeper acted: $it" }
		}
		openingHook = hookOrOther
	}

	private fun time(): Double = previous?.time ?: 0.0

	/**
	 * A front passing a signal drops it to STOP before the train enters the next section, so the drop is seen at
	 * the kernel's occupancy hook, one hook before the animation hook that names the signal: a pending drop is
	 * chained to a [Hook.SignalPassed] of the same instant, and becomes unchained once the clock moves on.
	 */
	private fun resolvePendingStops(hook: Hook) {
		if (pendingStops.isEmpty()) return
		val now = port.captureSnapshot().simTime
		val iterator = pendingStops.iterator()
		while (iterator.hasNext()) {
			val (signal, time) = iterator.next()
			when {
				hook is Hook.SignalPassed && hook.signal == signal -> {
					add(
						ExcludedRow.E3,
						hook.train,
						signal,
						hook.section?.let { grants[hook.train to it] },
						"${hook.train} passed $signal"
					)
					iterator.remove()
				}

				now > time -> {
					unchained += "$time: signal $signal dropped to STOP in a train process; no train passed it and " +
						"nothing was released"
					iterator.remove()
				}
			}
		}
	}

	private fun capture(): State {
		val snapshot: SimulationSnapshot = port.captureSnapshot()
		if (sectionByBlockId.isEmpty()) sectionByBlockId = snapshot.blocks.associate { it.blockId to it.sectionId }
		snapshot.blocks
			.filter { it.state == cz.vutbr.fit.interlockSim.objects.core.TrackFacility.State.OCCUPIED }
			.forEach { block -> block.trainId?.let { entered.getOrPut(it) { mutableSetOf() } += block.sectionId } }
		return State(
			time = snapshot.simTime,
			sectionOwner = snapshot.blocks.mapNotNull { b -> b.trainId?.let { b.sectionId to it } }.toMap(),
			switchOwner = snapshot.switches.mapNotNull { s -> s.ownerTrainId?.let { s.name to it } }.toMap(),
			stopSignals =
				snapshot.semaphores
					.filter { it.signal == Signal.STOP }
					.map { it.name }
					.toSet(),
			signalOwner = snapshot.signalClearances.associate { it.semaphoreName to it.clearedForTrainId }
		)
	}

	/** The changes since the last capture, sections freed before sections taken. */
	private fun diff(): List<Change> {
		val current = capture()
		val before = previous ?: current
		previous = current
		val changes = mutableListOf<Change>()
		for ((section, train) in before.sectionOwner) {
			if (current.sectionOwner[section] != train) changes += Change.SectionFreed(section, train)
		}
		for ((section, train) in current.sectionOwner) {
			if (before.sectionOwner[section] != train) changes += Change.SectionTaken(section, train)
		}
		for ((switch, train) in before.switchOwner) {
			if (current.switchOwner[switch] != train) changes += Change.ClaimDropped(switch, train)
		}
		for ((switch, train) in current.switchOwner) {
			if (before.switchOwner[switch] != train) changes += Change.ClaimTaken(switch, train)
		}
		(current.stopSignals - before.stopSignals).forEach { changes += Change.SignalStopped(it, before.signalOwner[it]) }
		(before.stopSignals - current.stopSignals).forEach { changes += Change.SignalCleared(it) }
		return changes
	}

	private fun add(
		row: ExcludedRow,
		train: String?,
		subject: String,
		predecessor: Predecessor?,
		passage: String? = null
	): ExcludedEvent = ExcludedEvent(events.size, row, time(), train, subject, predecessor, passage).also { events += it }

	/** Judges the changes of one train-process interval, opened and closed by [hooks]. */
	private fun judgeProcess(
		changes: List<Change>,
		hooks: Set<Hook>
	) {
		if (changes.isEmpty()) return
		val releases = mutableMapOf<String, ExcludedEvent>()
		val probes = mutableMapOf<String, ExcludedEvent>()
		for (change in changes.filterIsInstance<Change.SectionFreed>()) {
			val grant = grants.remove(change.train to change.section)
			when {
				Hook.Passage(change.section) in hooks -> {
					releases[change.train] =
						add(ExcludedRow.E1, change.train, change.section, grant, "tail of ${change.train} left ${change.section}")
				}

				change.train in exited -> {
					if (change.section !in entered[change.train].orEmpty()) {
						e2OutsideRoute += "${time()}: ${change.train} freed ${change.section} at its exit, never stood on it"
					}
					releases[change.train] = add(ExcludedRow.E2, change.train, change.section, grant)
				}

				else -> {
					unchained += "${time()}: $change in a train process, no passage and no exit"
				}
			}
		}
		lastRelease.putAll(releases)
		for (change in changes.filterIsInstance<Change.SectionTaken>()) {
			val admission = admissions[change.train]
			if (admission != null && (change.train !in everHeld || change.train in probes)) {
				val probe = probes.getOrPut(change.train) { add(ExcludedRow.E9, change.train, change.train, admission) }
				grants[change.train to change.section] = Predecessor.Event(probe.id)
			} else {
				unchained += "${time()}: $change in a train process, not an entry probe"
			}
		}
		changes.filterIsInstance<Change.SectionTaken>().forEach { everHeld += it.train }
		for (change in changes.filterIsInstance<Change.ClaimDropped>()) {
			val release = releases[change.train] ?: lastRelease[change.train]
			if (release != null) {
				add(ExcludedRow.E4, change.train, change.switch, Predecessor.Event(release.id))
			} else {
				unchained += "${time()}: $change in a train process, with no release of its owner"
			}
		}
		for (change in changes.filterIsInstance<Change.ClaimTaken>()) {
			if (change.train !in probes) unchained += "${time()}: $change in a train process, not an entry probe"
		}
		for (change in changes.filterIsInstance<Change.SignalStopped>()) {
			val passed = hooks.filterIsInstance<Hook.SignalPassed>().firstOrNull { it.signal == change.signal }
			// §1b.3: only the release by the train the signal was cleared for explains the drop.
			val release = change.owner?.let { releases[it] }
			when {
				passed != null -> {
					add(
						ExcludedRow.E3,
						passed.train,
						change.signal,
						passed.section?.let { grants[passed.train to it] },
						"${passed.train} passed ${change.signal}"
					)
				}

				release != null -> {
					add(ExcludedRow.E3, release.train, change.signal, Predecessor.Event(release.id))
				}

				else -> {
					pendingStops += change.signal to time()
				}
			}
		}
		// A signal cleared in a train process goes with the entry probe that set its route.
		for (change in changes.filterIsInstance<Change.SignalCleared>()) {
			if (probes.isEmpty()) unchained += "${time()}: $change in a train process, not an entry probe"
		}
	}

	/** Judges the changes one drained [commit] made. */
	private fun judgeCommit(
		commit: CommandCommit,
		ref: Predecessor.Command,
		changes: List<Change>
	) {
		val command = commit.command
		val train = command.trainOrNull()
		val reservation = command is LowLevelCommand.SetRoute || command is LowLevelCommand.RequestTrainRoute
		val release =
			command is LowLevelCommand.ReleaseRoute ||
				command is LowLevelCommand.ReleaseTrainRoutes ||
				command is LowLevelCommand.EmergencyCancel
		if (command is LowLevelCommand.Hold || command is LowLevelCommand.ReleaseHold) {
			unchained += "${time()}: $command: the recorder has no source for E7"
		}
		if (command is LowLevelCommand.AdmitTrain) {
			if (command.train in admitted()) {
				admissions[command.train] = ref
			} else {
				add(ExcludedRow.E8, command.train, command.train, ref)
			}
		}
		val result = commit.result
		if (result is CommitResult.RouteRequested && result.result is RouteRequestResult.Denied) {
			add(ExcludedRow.E6, train, "${command.routeName()}", ref)
		}
		for (change in changes) {
			when {
				change is Change.SectionTaken && reservation && change.train == train -> {
					grants[change.train to change.section] = ref
				}

				change is Change.ClaimTaken && reservation && change.train == train -> {
					Unit
				}

				change is Change.SignalCleared && reservation -> {
					Unit
				}

				change is Change.SectionFreed && release -> {
					grants.remove(change.train to change.section)
				}

				change is Change.ClaimDropped && release -> {
					Unit
				}

				change is Change.ClaimDropped && reservation && change.train != train -> {
					val earlier = lastRelease[change.train]
					if (earlier != null) {
						add(ExcludedRow.E5, change.train, change.switch, Predecessor.Both(ref, Predecessor.Event(earlier.id)))
					} else {
						unchained += "${time()}: E5 $change inside the commit of $command, no earlier release of ${change.train}"
					}
				}

				change is Change.SignalStopped && (release || reservation) -> {
					add(ExcludedRow.E3, train, change.signal, ref)
				}

				else -> {
					unchained += "${time()}: $change inside the commit of $command"
				}
			}
		}
	}

	/** R40 (1): no not-enforced conflicting pair live at once, read through #1592's view. */
	private fun checkNotEnforcedPairs(
		tick: Long,
		state: State
	) {
		for ((pairKey, first, second) in notEnforcedCrossings) {
			val firstOwner = state.sectionOwner[first] ?: continue
			val secondOwner = state.sectionOwner[second] ?: continue
			if (firstOwner != secondOwner) {
				notEnforcedLive += "tick $tick (${state.time}): $pairKey live at once, $first held by $firstOwner, " +
					"$second held by $secondOwner"
			}
		}
	}

	/**
	 * O2: an exited train whose teardown is done holds no section and no switch claim. The teardown
	 * (`Train` frees its reservations after its tail terminated) is done once the loop has pruned the train
	 * from its admitted trains, which it does for a terminated train at its next iteration.
	 */
	private fun checkResidue(state: State) {
		for (train in exited - admitted().toSet() - checkedAfterTeardown) {
			checkedAfterTeardown += train
			val registered = registry.getBlocks(train).map { BlockIdentity.stableBlockId(it) }
			residueOf(train, state.time, state.sectionOwner, state.switchOwner, registered)?.let { residue += it }
		}
	}

	private fun LowLevelCommand.trainOrNull(): String? =
		when (this) {
			is LowLevelCommand.SetRoute -> train
			is LowLevelCommand.RequestTrainRoute -> train
			is LowLevelCommand.ReleaseTrainRoutes -> train
			is LowLevelCommand.AdmitTrain -> train
			is LowLevelCommand.Hold -> train
			is LowLevelCommand.ReleaseHold -> train
			is LowLevelCommand.EmergencyHold -> train
			else -> null
		}

	private fun LowLevelCommand.routeName(): String =
		when (this) {
			is LowLevelCommand.SetRoute -> "$fromName→$toName"
			is LowLevelCommand.RequestTrainRoute -> "$fromName→$toName"
			else -> toString()
		}
}

/**
 * The O2 residue line of an exited [train] after its teardown at [time], or `null` when it holds nothing: a section
 * or a switch claim in the snapshot ([sectionOwner], [switchOwner]), or a block still registered to it in
 * `PathReservationRegistry` ([registeredBlocks]), which a FREE block hides from the snapshot.
 */
internal fun residueOf(
	train: String,
	time: Double,
	sectionOwner: Map<String, String>,
	switchOwner: Map<String, String>,
	registeredBlocks: List<String>
): String? {
	val sections = sectionOwner.filterValues { it == train }.keys
	val switches = switchOwner.filterValues { it == train }.keys
	if (sections.isEmpty() && switches.isEmpty() && registeredBlocks.isEmpty()) return null
	return "$time: exited $train still holds sections $sections, switch claims $switches and registered blocks " +
		"$registeredBlocks"
}
