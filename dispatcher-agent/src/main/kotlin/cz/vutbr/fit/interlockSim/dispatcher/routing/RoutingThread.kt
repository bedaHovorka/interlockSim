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

import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.SemiAutoRowHolder
import cz.vutbr.fit.interlockSim.command.rowSummary
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRuntime
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.DispatcherMode
import cz.vutbr.fit.interlockSim.sim.DispatcherModeState
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicLong

/**
 * The latest published planning snapshot (command-model ADR part 1 §2, P2): `ShuntingLoop.latestDispatchLoopSnapshot`
 * in production. A read of one published reference; it never waits for a capture (§5, C3).
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
fun interface PlanningSnapshotSource {
	fun latest(): DispatchLoopSnapshot
}

/**
 * Test seams of the [RoutingThread], all called on the routing thread. Production passes [NONE]. A test holds the
 * routing thread on a latch here, never on a sleep; #1482 injects its seeded delays here too.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
interface RoutingThreadHooks {
	/** Before the routing thread reads the snapshot N for [batch]. */
	fun beforeTranslate(batch: HighLevelCycleBatch) {
		// No hook by default.
	}

	/** After the translation, before [batch] is posted to the low-level queue. */
	fun beforePost(batch: LowLevelBatch) {
		// No hook by default.
	}

	/** After [batch] was posted (or found empty and not posted). */
	fun afterPost(batch: LowLevelBatch) {
		// No hook by default.
	}

	companion object {
		/** No hook. */
		val NONE: RoutingThreadHooks = object : RoutingThreadHooks {}
	}
}

/**
 * The routing thread of the LLM arm (command-model ADR part 1 §1-§2): it takes one [HighLevelCycleBatch] at a
 * time from its run's [RoutingInbox], translates it against ONE snapshot N, the latest published one when it
 * takes the batch, and posts the translator output to the [LowLevelCommandQueue] as one [LowLevelBatch]. The
 * simulation thread commits it at the first control-step drain D after it arrives.
 *
 * - **Thread rule (R4).** Its inputs are the planning snapshot, the #1471 [RouteTable] and the commands. It calls
 *   [CommandTranslator.translate] and [LowLevelCommandQueue.post], never a reservation, navigator or route-finder
 *   method, and it holds none of those types (`RoutingThreadIsolationArchitectureTest`, part (d) of
 *   `TranslatorIsolationArchitectureTest`).
 * - **Never blocks the simulation (R8).** It blocks only in [RoutingInbox.take]. It reads the published
 *   snapshot without waiting for a capture (C3), and the simulation never waits for it: a late batch commits at
 *   the next drain, or is refused `STALE_SNAPSHOT` there when D − N exceeds K.
 * - **No retry (§3.3).** Each batch is translated once. A refused command is not re-posted; the LLM sees the
 *   refusal in its next observation.
 * - **Authors.** A cycle can hold decisions of more than one author (an LLM cycle cut by its deadline: the tool
 *   emissions are `LLM`, the fallback's are `RULE_FALLBACK`). Each decision is translated with its own author and
 *   its position in the batch as `parentSeq`; all of them go into the one batch.
 * - **Supervised (mirroring `AgentDriverLoop`, Issue #847 R4-2).** A batch whose routing throws anything but an
 *   interrupt, an `Error` included, is not lost silently (only a JVM-level failure is rethrown after this, see
 *   `routeSupervised`): the failure is logged at ERROR with its cause and counted ([failureCount],
 *   [lastFailure]); every decision of the batch is refused `DROPPED_INVALID` ("Routing failed: …") through the
 *   ledger, so the next drain reports it to the agent and the run record; a command already registered for the
 *   batch is taken back unposted; and the loop goes on with the next batch.
 * - **Failure bound (Issue #1585, closing #1574).** One rule for this thread and the driver loop: after
 *   [maxConsecutiveFailures] batches in a row whose routing failed (a batch routed without a failure resets the
 *   count), the thread reports the bound once ([onFailureBound]; the context's dispatcher runtime then asks the
 *   simulation thread to end the run at its next control step, with `WatchdogStopCause.DISPATCHER_FAILURE_BOUND`)
 *   and ends. A routing thread that refuses every command forever would leave a run going on with no working
 *   dispatcher; ending it with a named cause makes the failure visible in the run record.
 *
 * Lifecycle: one routing thread per run. `RoutedPipeline` creates a fresh one for every run, and creating it
 * opens a new run on the [RoutingHandOff] ([RoutingHandOff.openRun]). [start] once, [close] once. [close]
 * interrupts the thread and waits for it at most [CLOSE_WAIT_MILLIS]; a batch in flight is dropped.
 *
 * @param handOff the context's hand-off; this routing thread takes from the inbox of the run it opens on it
 * @param maxConsecutiveFailures failed batches in a row that reach the failure bound
 * @param onFailureBound called once, on this thread, when the failure bound is reached
 * @param semiAutoRows the context's SEMI_AUTO row holder (Issue #1619); `null` for a pipeline with no GUI mode
 * @param modeState the operator's dispatcher mode (Issue #1619, ruling F1): read once per parent at post time; under
 *   SEMI_AUTO the parent's translated commands (all of its parts) go into [semiAutoRows] as one row instead of the
 *   low-level queue. It is an operator flag, not simulation state (the thread rule gains this one input).
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingThread(
	handOff: RoutingHandOff,
	private val snapshotSource: PlanningSnapshotSource,
	private val routeTable: RouteTable,
	private val queue: LowLevelCommandQueue,
	private val ledger: RoutedCommandLedger,
	private val hooks: RoutingThreadHooks = RoutingThreadHooks.NONE,
	private val maxConsecutiveFailures: Int = DispatcherRuntime.FAILURE_BOUND,
	private val onFailureBound: (Throwable) -> Unit = {},
	private val semiAutoRows: SemiAutoRowHolder? = null,
	private val modeState: DispatcherModeState? = null
) {
	companion object {
		private val logger = KotlinLogging.logger {}

		/** The name of the routing thread, which a test waits on to see it end. */
		const val THREAD_NAME = "dispatcher-routing"

		/**
		 * The denial text of an emergency command that reaches the routing thread (Issue #1735): by design none does,
		 * as the dispatcher's tool posts it to the emergency queue directly (command-model ADR part 1, the emergency path).
		 */
		const val EMERGENCY_NEVER_ROUTED =
			"An emergency command goes to the emergency queue directly and is never routed; it was not carried out"

		/** How long [close] waits for the thread to end after interrupting it. */
		const val CLOSE_WAIT_MILLIS: Long = 5_000L
	}

	private val inbox: RoutingInbox = handOff.openRun()
	private val translated = AtomicLong(0L)
	private val failures = AtomicLong(0L)

	/** Failed batches in a row; routing thread only. */
	private var consecutiveFailures = 0
	private val lock = Any()
	private var worker: Thread? = null

	/** The last exception a batch's routing threw, or `null`. */
	@Volatile
	var lastFailure: Throwable? = null
		private set

	/** The number of batches translated so far. */
	val translatedBatches: Long get() = translated.get()

	/** The number of batches whose routing threw; each was refused whole (see the class KDoc). */
	val failureCount: Long get() = failures.get()

	/**
	 * The cycles of this run not drained (Issue #1482, fix round 1): handed over and not yet posted (the batch in
	 * this thread's hands included), plus the distinct cycles of the batches posted to the low-level queue and of the
	 * SEMI_AUTO rows held and not yet drained (Issue #1619, review thread 3: a held row has left the outstanding
	 * count; a cycle with both a queued batch and a held row counts once). Read it on the simulation thread, which
	 * drains the queue.
	 */
	fun undrainedCycles(): Int =
		inbox.undrained {
			(queue.pendingCycleIds() + semiAutoRows?.pendingCycleIds().orEmpty()).size
		}

	/** The highest cycle id whose routing is over ([RoutingInbox.settledCycleId], Issue #1833); 0 before the first. */
	val settledCycleId: Long get() = inbox.settledCycleId

	/** Whether the thread was started and has not ended yet. */
	val isAlive: Boolean get() = synchronized(lock) { worker?.isAlive == true }

	/** Waits at most [timeoutMillis] for a started thread to end; `true` when it is not alive. */
	internal fun awaitEnd(timeoutMillis: Long = CLOSE_WAIT_MILLIS): Boolean {
		val thread = synchronized(lock) { worker } ?: return true
		thread.join(timeoutMillis)
		return !thread.isAlive
	}

	/** Starts the thread. A routing thread starts once: a new run gets a new routing thread. */
	fun start() {
		synchronized(lock) {
			check(worker == null) { "A routing thread starts once; a new run gets a new routing thread" }
			worker = Thread(::runLoop, THREAD_NAME).apply { isDaemon = true }
			checkNotNull(worker).start()
		}
	}

	/**
	 * Stops the thread: interrupts it and waits at most [CLOSE_WAIT_MILLIS] for it to end. A thread still alive
	 * then (a hook blocked uninterruptibly) is logged and left behind as a daemon. A no-op on a thread that never
	 * started or has ended.
	 */
	fun close() {
		val thread = synchronized(lock) { worker } ?: return
		if (!thread.isAlive) return
		thread.interrupt()
		thread.join(CLOSE_WAIT_MILLIS)
		if (thread.isAlive) {
			logger.warn { "Routing thread did not stop within $CLOSE_WAIT_MILLIS ms of its interrupt; left behind" }
		}
	}

	private fun runLoop() {
		try {
			while (!Thread.currentThread().isInterrupted) {
				if (!routeSupervised(inbox.take())) return
			}
		} catch (_: InterruptedException) {
			logger.debug { "Routing thread stopped" }
		}
	}

	/** What the routing of one batch did so far: for the refusal of a batch whose routing failed. */
	private class BatchProgress {
		val registered = mutableListOf<LowLevelCommand>()
		val refusedEntries = mutableSetOf<Int>()
		var posted = false
		var settled = false
	}

	/**
	 * [route]s [batch]. Any failure but an interrupt, an `Error` included (an `AssertionError` under `-ea`, a
	 * `StackOverflowError`), is logged at ERROR, counted and refuses the batch, and the loop goes on. The one
	 * exception is a [VirtualMachineError] other than a [StackOverflowError] (an `OutOfMemoryError`, an
	 * `InternalError`): it is logged, counted and refused the same way, then rethrown, because the JVM itself can
	 * no longer be trusted and carrying on would hide that; the thread then ends, loudly, with the cause logged. It
	 * reports the failure bound at once before it rethrows (Issue #1585), so the run ends at its next control step.
	 *
	 * @return `false` when this failure reached the failure bound (Issue #1585): the bound was reported and the
	 *   thread ends.
	 */
	private fun routeSupervised(batch: HighLevelCycleBatch): Boolean {
		val progress = BatchProgress()
		try {
			route(batch, progress)
			consecutiveFailures = 0
			return true
		} catch (e: InterruptedException) {
			// Interrupted by close(): the batch in hand is dropped and stays outstanding, counted as undrained.
			throw e
		} catch (e: Throwable) {
			if (!progress.settled) inbox.settle()
			failures.incrementAndGet()
			lastFailure = e
			logger.error(e) {
				"Routing thread: routing cycle ${batch.cycleId} (observed at tick ${batch.observedTick}) failed " +
					"(${failures.get()} failed batches so far); its decisions are refused and the thread goes on"
			}
			try {
				if (!progress.posted) refuseGuarded(batch, progress, e)
			} finally {
				// Issue #1833: settled for the driver only once the refusals the next drain reports are published.
				inbox.publishSettled(batch.cycleId)
			}
			if (e is VirtualMachineError && e !is StackOverflowError) {
				// The thread dies on it: report the failure bound first, so the run ends instead of going on with no
				// routing (traffic-simulation-expert ruling on #1669).
				onFailureBound(e)
				throw e
			}
			return !reachedFailureBound(e)
		}
	}

	/** Counts one more failed batch in a row; at the bound, reports it once (Issue #1585). */
	private fun reachedFailureBound(failure: Throwable): Boolean {
		consecutiveFailures++
		if (consecutiveFailures < maxConsecutiveFailures) return false
		logger.error(failure) {
			"Routing thread: $consecutiveFailures routing batches failed in a row, the dispatcher failure bound; " +
				"the run is ended at its next control step and the routing thread stops"
		}
		onFailureBound(failure)
		return true
	}

	/** [refuseUnposted], whose own failure is logged and never ends the loop. */
	private fun refuseGuarded(
		batch: HighLevelCycleBatch,
		progress: BatchProgress,
		failure: Throwable
	) {
		try {
			refuseUnposted(batch, progress, failure)
		} catch (e: InterruptedException) {
			throw e
		} catch (e: Throwable) {
			logger.error(e) { "Routing thread: refusing the failed cycle ${batch.cycleId} failed too; it is lost" }
		}
	}

	/**
	 * The refusal of a batch whose routing failed before it was posted: its registered commands are taken back
	 * and every decision not refused already is refused `DROPPED_INVALID`. A batch that failed after its post
	 * (in a hook) is drained and reported as usual.
	 */
	private fun refuseUnposted(
		batch: HighLevelCycleBatch,
		progress: BatchProgress,
		failure: Throwable
	) {
		progress.registered.forEach { command -> ledger.take(command)?.let(ledger::forgetParts) }
		val denial = refusal("Routing failed: ${failure::class.simpleName}: ${failure.message}")
		batch.entries.forEachIndexed { index, entry ->
			if (index !in progress.refusedEntries) ledger.refuse(entry, denial, batch.cycleId)
		}
	}

	/** Translates [batch] against the latest published snapshot and posts it as one low-level batch. */
	private fun route(
		batch: HighLevelCycleBatch,
		progress: BatchProgress
	) {
		hooks.beforeTranslate(batch)
		val snapshot = snapshotSource.latest()
		val commands = mutableListOf<LowLevelCommand>()
		val rows = mutableListOf<Pair<LowLevelBatch, String>>()
		batch.entries.forEachIndexed { index, entry ->
			val translation = translateOne(snapshot, batch, index.toLong(), entry)
			if (translation.refused) progress.refusedEntries += index
			progress.registered += translation.commands
			if (holdsRow(translation)) {
				val row = LowLevelBatch(batch.cycleId, batch.observedTick, snapshot.tick, translation.commands)
				rows += row to entry.command.rowSummary()
			} else {
				commands += translation.commands
			}
		}
		val lowLevel = LowLevelBatch(batch.cycleId, batch.observedTick, snapshot.tick, commands)
		translated.incrementAndGet()
		hooks.beforePost(lowLevel)
		inbox.settle {
			if (commands.isNotEmpty()) {
				queue.post(lowLevel)
				progress.posted = true
			}
			// Issue #1619 (ruling F1): a SEMI_AUTO parent waits translated in the row holder, not in the queue.
			rows.forEach { (row, summary) -> checkNotNull(semiAutoRows).hold(row, summary, routed = true) }
			if (rows.isNotEmpty()) progress.posted = true
			// Issue #1833: settled for the driver in one step with the post, so a drain sees both or neither.
			inbox.publishSettled(batch.cycleId)
		}
		progress.settled = true
		hooks.afterPost(lowLevel)
	}

	/** The commands one decision translated to, registered with the ledger, and whether it was refused. */
	private class EntryTranslation(
		val commands: List<LowLevelCommand>,
		val refused: Boolean
	)

	/**
	 * The low-level commands of [entry], each registered with its parent before the batch is posted. A translator
	 * refusal or an emergency command is recorded as a refusal for the next drain and translates to nothing. The
	 * rule (Issue #1735, command-model ADR part 1, the emergency path): an emergency command goes from the
	 * dispatcher's tool straight to the emergency queue and is never part of a routing batch, so one that reaches
	 * this thread is refused by design ([EMERGENCY_NEVER_ROUTED]). Every parent has a command form since the decision
	 * type retired (Issue #1634).
	 */
	private fun translateOne(
		snapshot: DispatchLoopSnapshot,
		batch: HighLevelCycleBatch,
		parentSeq: Long,
		entry: RoutedDecision
	): EntryTranslation {
		val command = entry.command
		val translation =
			CommandTranslator.translate(
				snapshot,
				routeTable,
				listOf(command),
				entry.correlation.author,
				batch.cycleId,
				observedTick = batch.observedTick,
				firstParentSeq = parentSeq
			)
		translation.refusals.forEach { ledger.refuse(entry, it.denial, batch.cycleId) }
		if (translation.emergency.isNotEmpty()) {
			ledger.refuse(entry, refusal(EMERGENCY_NEVER_ROUTED), batch.cycleId)
		}
		translation.batch.commands.forEach { ledger.register(it, entry) }
		val refused = translation.refusals.isNotEmpty() || translation.emergency.isNotEmpty()
		return EntryTranslation(translation.batch.commands, refused)
	}

	private fun refusal(detail: String): Denial = Denial.Plain(DenialCode.DROPPED_INVALID, detail)

	/**
	 * Whether the parent of [translation] waits as a SEMI_AUTO row (Issue #1619, ruling F1): the mode is read once per
	 * parent, here at post time, and a parent the translator refused, or one with nothing to commit, never waits.
	 */
	private fun holdsRow(translation: EntryTranslation): Boolean =
		semiAutoRows != null &&
			!translation.refused &&
			translation.commands.isNotEmpty() &&
			modeState?.getEffectiveMode() == DispatcherMode.SEMI_AUTO
}
