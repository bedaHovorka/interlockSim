/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelAvailability
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelShowReply
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.future.await
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Per-run slot for the LLM run's model profile (Issue #1531), read once per run through
 * [ModelfileHashSource.show]; since Issue #1626 the same read also carries the model's availability, which the LLM
 * run preflight ([LlmRunPreflight]) checks before the run starts ([awaitReplyBlocking]).
 *
 * ## Why this exists
 *
 * The read used to run inline while the LLM example was built, so an unreachable Ollama held the
 * calling thread (on the GUI path, the thread that opens the run window) for the whole `/api/show`
 * bound. Now the example [start]s the read on its own daemon thread and goes on; the read must be
 * complete before the first LLM cycle, so the agent driver thread suspends in [await] at the start
 * of [AgentDriverLoop.run] (cancelling the driver ends that wait at once), and the run recorder
 * calls [awaitBlocking] whenever it builds a snapshot, so every snapshot of the run carries the one
 * result.
 *
 * ## Rules
 *
 * - **One read per run.** [start] runs [ModelfileHashSource.show] exactly once; a second [start]
 *   fails. Nothing is cached across runs by tag name: a rebuilt Modelfile under the same tag is
 *   the misconfiguration the profile exists to expose.
 * - **A failed read is absent.** A source that throws, or one that has not answered within
 *   [awaitBound], records the tag with both figures `null`, and that record is final: a late
 *   answer does not replace it, so two snapshots of one run never disagree.
 * - **No read in a rule-based arm.** Only an LLM example calls [start]; a holder that never
 *   started returns `null` from [await] and [awaitBlocking] at once.
 * - **Start before the run.** [start] must be called while the example is built, before the
 *   context starts its main process: the driver loop and the recorder treat a holder that is not
 *   [isStarted] as a run with no LLM, so a late start would leave the first cycle — and any setting
 *   later derived from the profile — on its no-profile defaults without an error.
 *
 * ## Where the wait can be felt
 *
 * - **Before cycle 1.** The driver thread waits up to [awaitBound] before its first cycle; the
 *   simulation thread does not wait for the driver, so in a headless run the simulation clock
 *   advances meanwhile with no dispatcher decisions (only when Ollama hangs: an unreachable one
 *   fails fast, and a live one answers in milliseconds).
 * - **At `finish()`.** The recorder's [awaitBlocking] can wait up to [awaitBound] from [start]. When
 *   a GUI LLM run is stopped within that time while Ollama hangs, `finish()` runs on the Swing event
 *   dispatch thread, so the stop can freeze the window for the rest of the bound.
 *
 * Bound `scoped` on the `DefaultSimulationContext` scope in `dispatcherAgentModule`, like
 * [AgentDriverLoopHolder]: never `Scope.declare` it (in Koin 3.5 a declared instance leaked to later
 * contexts, Issue #1317; see [ContextSlots]).
 *
 * @param awaitBound Upper bound of the read as seen by its readers. Above
 *   `OllamaModelfileHashSource.DEFAULT_TIMEOUT` (5 s), so that bound normally ends the read first;
 *   this one only stops a source that ignores its own bound from holding the run.
 */
class ModelProfileHolder(
	private val awaitBound: Duration = DEFAULT_AWAIT_BOUND
) {
	@Volatile
	private var read: CompletableFuture<ModelShowReply>? = null

	/** `true` once [start] was called for this run, whether or not the read has a result yet. */
	val isStarted: Boolean
		get() = read != null

	/** `true` once the read has a result, or when no read was started (nothing to wait for). */
	val isComplete: Boolean
		get() = read?.isDone ?: true

	/**
	 * Starts the one read of this run for [tag] on a daemon thread and returns at once.
	 *
	 * @throws IllegalStateException if a read was already started: one run reads its profile once.
	 */
	@Synchronized
	fun start(
		tag: String,
		source: ModelfileHashSource
	) {
		check(read == null) { "The model profile of this run is already being read" }
		val absentProfile = ModelProfileRecord(tag = tag, modelfileSha256 = null, numPredict = null)
		val overBound =
			ModelShowReply(
				absentProfile,
				ModelAvailability.Unreachable("the model profile read did not finish within ${awaitBound.toMillis()} ms")
			)
		val future =
			CompletableFuture<ModelShowReply>()
				.completeOnTimeout(overBound, awaitBound.toMillis(), TimeUnit.MILLISECONDS)
		read = future
		val reader =
			Thread({
				val profile =
					try {
						source.show(tag)
					} catch (e: Throwable) {
						// A one-shot metadata read has no state to corrupt; any failure means absent.
						logger.warn(e) { "ModelProfileHolder: the model profile read of '$tag' failed; recorded as absent" }
						ModelShowReply(absentProfile, ModelAvailability.Failed(e.message ?: e.javaClass.simpleName))
					}
				if (!future.complete(profile)) {
					logger.warn {
						"ModelProfileHolder: the model profile read of '$tag' ended after the " +
							"${awaitBound.toMillis()} ms bound; the run keeps it recorded as absent"
					}
				}
			}, READER_THREAD_NAME)
		reader.isDaemon = true
		reader.start()
	}

	/**
	 * The profile of this run, suspending while the read is still running (at most [awaitBound]
	 * from [start]); `null` when no read was started (a run with no LLM). Cancellable: a cancelled
	 * caller stops waiting at once, and the read itself goes on for the other readers: each caller
	 * awaits its own dependent stage, because kotlinx's `CompletionStage.await()` cancels the future
	 * it waits on when its caller is cancelled, and that must not end the run's shared read.
	 */
	suspend fun await(): ModelProfileRecord? = read?.thenApply { it.profile }?.await()

	/**
	 * Blocking form of [await] for callers that cannot suspend (the run recorder's `snapshot()` and
	 * `finish()`): blocks the calling thread for at most [awaitBound] from [start].
	 */
	fun awaitBlocking(): ModelProfileRecord? = read?.join()?.profile

	/**
	 * The whole result of the read, profile and availability (Issue #1626), blocking for at most [awaitBound] from
	 * [start]; `null` when no read was started (a run with no LLM). The LLM run preflight reads it before the run
	 * starts, on a worker thread: never on the event dispatch thread, never in a kDisco process.
	 */
	fun awaitReplyBlocking(): ModelShowReply? = read?.join()

	/**
	 * Runs [action] with the read's result once it has one, on the thread that completes the read (or at once, on
	 * the caller's thread, when it already has one); never when no read was started. For a reader that must not
	 * wait, such as the GUI dispatcher dock (Issue #1587), which hands the result over to its own thread.
	 */
	fun whenComplete(action: (ModelProfileRecord) -> Unit) {
		read?.thenAccept { action(it.profile) }
	}

	companion object {
		private val logger = KotlinLogging.logger {}

		/**
		 * Default [awaitBound]: a margin over the source's own bound
		 * (`OllamaModelfileHashSource.DEFAULT_TIMEOUT`, 5 s, connect included) for thread start-up
		 * and any blocking DNS outside the coroutine timeout.
		 */
		val DEFAULT_AWAIT_BOUND: Duration = Duration.ofSeconds(10)

		/** Name of the thread that runs the read. */
		const val READER_THREAD_NAME: String = "model-profile-read"
	}
}
