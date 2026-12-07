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
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.toHighLevelCommand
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
 * time from the [RoutingHandOff], translates it against ONE snapshot N, the latest published one when it takes
 * the batch, and posts the translator output to the [LowLevelCommandQueue] as one [LowLevelBatch]. The
 * simulation thread commits it at the first control-step drain D after it arrives.
 *
 * - **Thread rule (R4).** Its inputs are the planning snapshot, the #1471 [RouteTable] and the commands. It calls
 *   [CommandTranslator.translate] and [LowLevelCommandQueue.post], never a reservation, navigator or route-finder
 *   method, and it holds none of those types (`RoutingThreadIsolationArchitectureTest`, part (d) of
 *   `TranslatorIsolationArchitectureTest`).
 * - **Never blocks the simulation (R8).** It blocks only in [RoutingHandOff.take]. It reads the published
 *   snapshot without waiting for a capture (C3), and the simulation never waits for it: a late batch commits at
 *   the next drain, or is refused `STALE_SNAPSHOT` there when D − N exceeds K.
 * - **No retry (§3.3).** Each batch is translated once. A refused command is not re-posted; the LLM sees the
 *   refusal in its next observation.
 * - **Authors.** A cycle can hold decisions of more than one author (an LLM cycle cut by its deadline: the tool
 *   emissions are `LLM`, the fallback's are `RULE_FALLBACK`). Each decision is translated with its own author and
 *   its position in the batch as `parentSeq`; all of them go into the one batch.
 *
 * Lifecycle: [start] once, [close] once. [close] interrupts the thread and joins it; a batch in flight is dropped.
 *
 * @since Issue #1481 (Goal 9B SP5.8)
 */
class RoutingThread(
	private val handOff: RoutingHandOff,
	private val snapshotSource: PlanningSnapshotSource,
	private val routeTable: RouteTable,
	private val queue: LowLevelCommandQueue,
	private val ledger: RoutedCommandLedger,
	private val hooks: RoutingThreadHooks = RoutingThreadHooks.NONE
) {
	private companion object {
		private val logger = KotlinLogging.logger {}
		private const val THREAD_NAME = "dispatcher-routing"
	}

	private val translated = AtomicLong(0L)
	private val worker = Thread(::runLoop, THREAD_NAME).apply { isDaemon = true }

	/** The number of batches translated so far. */
	val translatedBatches: Long get() = translated.get()

	/** Starts the thread. */
	fun start() = worker.start()

	/** Stops the thread and waits for it to end. A no-op on a thread that never started. */
	fun close() {
		if (!worker.isAlive) return
		worker.interrupt()
		worker.join()
	}

	private fun runLoop() {
		try {
			while (!Thread.currentThread().isInterrupted) {
				route(handOff.take())
			}
		} catch (_: InterruptedException) {
			logger.debug { "Routing thread stopped" }
		}
	}

	/** Translates [batch] against the latest published snapshot and posts it as one low-level batch. */
	private fun route(batch: HighLevelCycleBatch) {
		hooks.beforeTranslate(batch)
		val snapshot = snapshotSource.latest()
		val commands = mutableListOf<LowLevelCommand>()
		batch.entries.forEachIndexed { index, entry ->
			commands += translateOne(snapshot, batch, index.toLong(), entry)
		}
		val lowLevel = LowLevelBatch(batch.cycleId, batch.observedTick, snapshot.tick, commands)
		translated.incrementAndGet()
		hooks.beforePost(lowLevel)
		if (commands.isNotEmpty()) queue.post(lowLevel)
		hooks.afterPost(lowLevel)
	}

	/**
	 * The low-level commands of [entry], each registered with its parent before the batch is posted. A decision
	 * with no command form, a translator refusal or a restricting command (whose emergency channel is #1484's) is
	 * recorded as a refusal for the next drain and translates to nothing.
	 */
	private fun translateOne(
		snapshot: DispatchLoopSnapshot,
		batch: HighLevelCycleBatch,
		parentSeq: Long,
		entry: RoutedDecision
	): List<LowLevelCommand> {
		val command = entry.decision.toHighLevelCommand()
		if (command == null) {
			ledger.refuse(entry, refusal("${entry.decision::class.simpleName} has no command form"))
			return emptyList()
		}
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
		translation.refusals.forEach { ledger.refuse(entry, it.denial) }
		if (translation.emergency.isNotEmpty()) {
			ledger.refuse(entry, refusal("The emergency channel is not wired yet"))
		}
		translation.batch.commands.forEach { ledger.register(it, entry) }
		return translation.batch.commands
	}

	private fun refusal(detail: String): Denial = Denial.Plain(DenialCode.DROPPED_INVALID, detail)
}
