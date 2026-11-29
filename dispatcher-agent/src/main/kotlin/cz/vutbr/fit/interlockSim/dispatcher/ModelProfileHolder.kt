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

import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelProfileRecord
import cz.vutbr.fit.interlockSim.dispatcher.executor.ModelfileHashSource
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Per-run slot for the LLM run's model profile (Issue #1531), read once per run through
 * [ModelfileHashSource.fetch].
 *
 * ## Why this exists
 *
 * The read used to run inline while the LLM example was built, so an unreachable Ollama held the
 * calling thread (on the GUI path, the thread that opens the run window) for the whole `/api/show`
 * bound. Now the example [start]s the read on its own daemon thread and goes on; the read must be
 * complete before the first LLM cycle, so the agent driver thread calls [await] at the start of
 * [AgentDriverLoop.run], and the run recorder calls it whenever it builds a snapshot, so every
 * snapshot of the run carries the one result.
 *
 * ## Rules
 *
 * - **One read per run.** [start] runs [ModelfileHashSource.fetch] exactly once; a second [start]
 *   fails. Nothing is cached across runs by tag name: a rebuilt Modelfile under the same tag is
 *   the misconfiguration the profile exists to expose.
 * - **A failed read is absent.** A source that throws, or one that has not answered within
 *   [awaitBound], records the tag with both figures `null`, and that record is final: a late
 *   answer does not replace it, so two snapshots of one run never disagree.
 * - **No read in a rule-based arm.** Only an LLM example calls [start]; a holder that never
 *   started returns `null` from [await] at once.
 *
 * Bound `scoped` on the `DefaultSimulationContext` scope in `dispatcherAgentModule`, like
 * [AgentDriverLoopHolder]: never `Scope.declare` it (a declared instance leaks to later contexts,
 * Issue #1317). Later run-start settings derived from the profile (inference timeout, idle-work
 * bound, lead time; Goal 9B Order 7) belong in this same holder, read after [await].
 *
 * @param awaitBound Upper bound of the read as seen by its readers. Above
 *   `OllamaModelfileHashSource.DEFAULT_TIMEOUT` (5 s), so that bound normally ends the read first;
 *   this one only stops a source that ignores its own bound from holding the run.
 */
class ModelProfileHolder(
	private val awaitBound: Duration = DEFAULT_AWAIT_BOUND
) {
	@Volatile
	private var read: CompletableFuture<ModelProfileRecord>? = null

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
		val absent = ModelProfileRecord(tag = tag, modelfileSha256 = null, numPredict = null)
		val future =
			CompletableFuture<ModelProfileRecord>()
				.completeOnTimeout(absent, awaitBound.toMillis(), TimeUnit.MILLISECONDS)
		read = future
		val reader =
			Thread({
				val profile =
					try {
						source.fetch(tag)
					} catch (e: Exception) {
						logger.warn(e) { "ModelProfileHolder: the model profile read of '$tag' failed; recorded as absent" }
						absent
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
	 * The profile of this run, waiting for the read when it is still running (at most [awaitBound]
	 * from [start]); `null` when no read was started (a run with no LLM).
	 */
	fun await(): ModelProfileRecord? = read?.join()

	companion object {
		private val logger = KotlinLogging.logger {}

		/** Default [awaitBound]: the source's own 5 s bound plus DNS/connect and thread start-up. */
		val DEFAULT_AWAIT_BOUND: Duration = Duration.ofSeconds(10)

		/** Name of the thread that runs the read. */
		const val READER_THREAD_NAME: String = "model-profile-read"
	}
}
