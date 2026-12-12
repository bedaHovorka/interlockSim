/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.routing

import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.replay.CommandStreamRecording
import cz.vutbr.fit.interlockSim.command.replay.RailwayEventLog
import cz.vutbr.fit.interlockSim.command.replay.RailwayLogSnapshot
import cz.vutbr.fit.interlockSim.command.replay.RecordedCommand
import cz.vutbr.fit.interlockSim.command.replay.ReplayHeader
import cz.vutbr.fit.interlockSim.command.replay.ReplayOutcome
import cz.vutbr.fit.interlockSim.command.replay.emergencyParent
import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.sim.metrics.RunRecord
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private val logger = KotlinLogging.logger {}

/**
 * The command stream of one ended run (Issue #1482, fix round 1), frozen on the simulation thread at the run's
 * `RunEnded`: immutable, so any thread may read it. [recording] adds the railway figures of the run record, itself
 * an immutable value.
 *
 * @property header the replay header of the run
 * @property requestedEndTime the run's end time, in simulated seconds
 * @property log the run's canonical railway event log, frozen
 * @property commands the run's drained commands that have a parent, in seq order
 * @property undrainedCycles the cycles the run ended with still handed over, in the routing thread's hands or queued.
 *   A cycle refused whole at translation (no accepted commands at all) is settled, never queued, so it is not
 *   counted: its refusals are drained at the next drain and it counts as a refused cycle ([refusedAtTranslation],
 *   Issue #1572), or, when the run ended first, only in the routing run's close warning. A PARTIALLY refused cycle
 *   (a decision refused at translation, its other commands accepted) can be counted here AND as a refused cycle;
 *   both figures stay diagnostic, out of the compared railway outcome.
 * @property dispatcherModeAlwaysAuto whether the dispatcher mode was AUTO at every sample of the run
 *   ([CommandStreamCapture.noteDispatcherMode])
 * @property generation the number of the run among the runs of its context, from 1
 * @property refusedAtTranslation the cycles with a decision refused at translation and reported at a drain (Issue
 *   #1572); the cycle counters count them, a cycle refused whole as refused
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class CapturedRun(
	val header: ReplayHeader,
	val requestedEndTime: Double,
	val log: RailwayLogSnapshot,
	val commands: List<RecordedCommand>,
	val undrainedCycles: Long,
	val dispatcherModeAlwaysAuto: Boolean,
	val generation: Long,
	val refusedAtTranslation: Set<Long> = emptySet()
) {
	/** The run's recording, with the railway figures of [record] (`null` when the run delivered no run record). */
	fun recording(record: RunRecord?): CommandStreamRecording =
		CommandStreamRecording(
			header = header,
			requestedEndTime = requestedEndTime,
			trains = log.trains,
			commands = commands,
			outcome = ReplayOutcome.of(log, record),
			dispatcherModeAlwaysAuto = dispatcherModeAlwaysAuto
		)
}

/**
 * The recording side of Issue #1482 for the runs of the LLM arm's routed path on one context: the canonical railway
 * event log ([log], attached at construction, so build the capture before the context's first `run()`) and, at the
 * end of every run, the [CapturedRun] of that run.
 *
 * The arm's drain feeds [onCommit] (the applier's `commitObserver`), so every drained command is a railway event
 * too. The same capture serves a replay ([RoutedReplayFeeder]), whose drain is the same applier's.
 *
 * **Per run, frozen at `RunEnded` (fix round 1).** The capture subscribes itself to the context's `RunEnded`, which
 * the simulation thread delivers when the kernel has stopped. There [runEnded] freezes the run: the event log, the
 * stamps of the run's [RoutingRun] and its undrained cycles, as one [CapturedRun]; then it clears the log, so a
 * second run of the same context (a GUI Stop and Start) records nothing of the first. Nothing else reads the log,
 * the stamps or the low-level queue from another thread: a run-end finalizer only takes the published
 * [CapturedRun] ([tryClaim], [awaitClaim]). A GUI manual stop reports STOPPED before the simulation thread
 * delivers `RunEnded`; its finalizer waits for the run off the EDT ([awaitClaim]).
 *
 * @param env the run's environment
 * @param pipeline the routed pipeline, whose current run's stamps are the stream
 * @param header the replay header of the run (its generator seed and network file)
 * **Dispatcher mode (fix round 2).** A replay runs in AUTO with no approver, so a run in which the effective mode
 * left AUTO (an operator switched to MANUAL or SEMI_AUTO, where a prompt can be rejected) cannot be replayed
 * faithfully. [noteDispatcherMode] samples [dispatcherModeIsAuto] on the simulation thread at every control step and
 * at every commit; the frozen run says whether every sample was AUTO.
 *
 * @param requestedEndTime the run's end time, in simulated seconds
 * @param dispatcherModeIsAuto whether the effective dispatcher mode is AUTO now; a run with no mode state is AUTO
 * @since Issue #1482 (Goal 9B SP5.9)
 */
class CommandStreamCapture(
	env: SimulationEnvironment,
	val pipeline: RoutedPipeline,
	val header: ReplayHeader,
	val requestedEndTime: Double,
	private val dispatcherModeIsAuto: () -> Boolean = { true }
) {
	/** The canonical railway event log of the run in progress; cleared at every run end. */
	val log: RailwayEventLog = RailwayEventLog(env).also { it.attach() }

	private val lock = ReentrantLock()
	private val published = lock.newCondition()

	/** The last run frozen, or `null` before the first run end. */
	@Volatile
	private var latest: CapturedRun? = null

	/** How many runs ended; guarded by [lock]. */
	private var runsEnded = 0L

	/** The generation of the last run a finalizer claimed, or skipped; guarded by [lock]. */
	private var claimed = 0L

	/** The routing run frozen at the last run end; simulation thread only. */
	private var lastFrozen: RoutingRun? = null

	/** Whether a sample of the run in progress found the dispatcher mode other than AUTO; simulation thread only. */
	private var modeLeftAuto = false

	init {
		env.onRunEnded { runEnded() }
	}

	/** The drain's commit observer: every drained command becomes a railway event. */
	fun onCommit(commit: CommandCommit) {
		noteDispatcherMode()
		log.onCommit(commit)
	}

	/** Simulation thread, at every control step and commit: samples whether the dispatcher mode is AUTO. */
	fun noteDispatcherMode() {
		if (!dispatcherModeIsAuto()) modeLeftAuto = true
	}

	/**
	 * Simulation thread, at a run's `RunEnded` (the capture subscribes itself): freezes the run and clears the log
	 * for the next one. A routing run frozen already (the next run's driver never started one) gives no stamps
	 * and no undrained cycles: they belong to the earlier run.
	 */
	fun runEnded() {
		val current = pipeline.current
		val run = current.takeUnless { it === lastFrozen }
		lastFrozen = current
		val frozenLog = log.freeze()
		val commands = run?.let { commandsOf(it.stamps.stamps()) }.orEmpty()
		val undrained = run?.undrainedCycles() ?: 0L
		val refusedAtTranslation = run?.stamps?.refusedAtTranslation().orEmpty()
		noteDispatcherMode()
		val alwaysAuto = !modeLeftAuto
		log.clear()
		modeLeftAuto = false
		lock.withLock {
			runsEnded++
			latest =
				CapturedRun(
					header,
					requestedEndTime,
					frozenLog,
					commands,
					undrained,
					alwaysAuto,
					runsEnded,
					refusedAtTranslation
				)
			published.signalAll()
		}
	}

	/** The last run frozen, or `null` before the first run end. Any thread. */
	fun latestRun(): CapturedRun? = latest

	/** The last run's recording, with the figures of [record]; read it after the run. */
	fun recording(record: RunRecord?): CommandStreamRecording =
		checkNotNull(latest) { "No run of this context has ended yet" }.recording(record)

	/** The cycles the last run ended with undrained (ADR part 1 §3.2), frozen at its run end; 0 before one. */
	fun undrainedCycles(): Long = latest?.undrainedCycles ?: 0L

	/**
	 * Claims the run that ended and that no finalizer claimed before, or returns `null` when there is none yet. It
	 * never waits. Any thread.
	 */
	fun tryClaim(): CapturedRun? = lock.withLock { claimLocked() }

	/**
	 * Waits for the run in progress to end and claims it: up to [attempts] waits of [intervalMillis] each that time
	 * out (the one-shot re-read of a manual stop, which reports STOPPED before `RunEnded`). A wait woken by a run end
	 * looks for a claimable run at once and spends no attempt, so the end of a run skipped before (one that gave
	 * nothing to claim) does not use up the wait; only a run end wakes it, so the waits stay bounded. `null` when the
	 * run did not end in time; that run is then skipped, so a late end of it is never claimed for the next run. Never
	 * call it on the EDT.
	 *
	 * A run that never delivers `RunEnded` while its context runs again would make the next run's recording skipped.
	 * The only such path is an engine stall: it is persisted by `persistEngineStall`, which never touches the claims,
	 * and its run thread keeps spinning, so the context does not run again.
	 */
	fun awaitClaim(
		attempts: Int = RUN_END_WAIT_ATTEMPTS,
		intervalMillis: Long = RUN_END_WAIT_INTERVAL_MILLIS
	): CapturedRun? =
		lock.withLock {
			var timedOutWaits = 0
			var run = claimLocked()
			while (run == null && timedOutWaits < attempts) {
				// Woken by a run end: look for a claimable run at once; only a wait that timed out spends an attempt.
				val signalled = published.await(intervalMillis, TimeUnit.MILLISECONDS)
				if (!signalled) timedOutWaits++
				run = claimLocked()
			}
			run ?: null.also { claimed = runsEnded + 1 }
		}

	private fun claimLocked(): CapturedRun? {
		val run = latest
		if (run == null || run.generation <= claimed) return null
		claimed = run.generation
		return run
	}

	/** The stamps with a parent, as recorded commands: a stamp without one (no command form) has nothing to replay. */
	private fun commandsOf(stamps: List<CommandStamp>): List<RecordedCommand> =
		stamps.mapNotNull { stamp ->
			// Issue #1484: an emergency command is recorded with its cancel_route(emergency) parent, or with none for
			// EMERGENCY_SYSTEM.
			val parent = stamp.parent ?: stamp.command.emergencyParent()
			val system = stamp.command.author == ActionAuthor.EMERGENCY_SYSTEM
			if (parent == null && !(system && stamp.emergencyPostedTick != null)) {
				// Issue #1484 review: a recording invariant (a parentless command is EMERGENCY_SYSTEM's) leaves an LLM or
				// OPERATOR emergency hold out of the stream; it ran, so the replay would miss an action. Say so.
				if (stamp.emergencyPostedTick != null) {
					logger.warn {
						"Emergency command ${stamp.command::class.simpleName} of ${stamp.command.author} has no parent " +
							"and is left out of the command stream: a replay of this run will not carry it out"
					}
				}
				return@mapNotNull null
			}
			RecordedCommand.of(
				stamp.seq,
				CommandCommit(
					stamp.cycleId,
					stamp.observedTick,
					stamp.snapshotTick,
					stamp.drainTick,
					stamp.command,
					stamp.result,
					stamp.emergencyPostedTick
				),
				parent
			)
		}

	companion object {
		/** How often [awaitClaim] re-reads by default: 10 times. */
		const val RUN_END_WAIT_ATTEMPTS: Int = 10

		/** How long each wait of [awaitClaim] lasts by default, in milliseconds. */
		const val RUN_END_WAIT_INTERVAL_MILLIS: Long = 100L
	}
}
