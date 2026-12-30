/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

/**
 * The skipped-trains note of the next cycle message (Issue #1413). Since #1413 the LLM runtime has no rule fallback:
 * in a cycle that gives no command for a train, nothing acts for it and it waits at STOP. The next cycle message then
 * names the trains whose NEXT SECTION was offered and for which no route request was accepted, except with
 * `PromptVariant.V2_REAL_CALLS`, whose message leaves the note out (Issue #1804). They are the trains of
 * `TickRecord.nextSectionOffers`, `NextSectionOfferCount.skippedTrainIds`). That is the measured fact: a train that got
 * only another accepted command, such as a cancel, is still named.
 *
 * The note's rules (agent-architect, 2026-12-08; traffic-simulation-expert ruling of 2026-12-12):
 * - it names only those trains, sorted by id so a replay renders the same text;
 * - at most [MAX_TRAIN_LINES] train lines, then "and n more";
 * - it states a fact and the count of cycles in a row without any command; it never states a cause and never
 *   names the idle bound of the run watchdog.
 *
 * Written by `KoogAgentPlanAdapter` after each cycle ([recordCycle]) and read by `KoogDispatchAgentImpl` when it builds
 * the next cycle message ([renderPromptBlock]). It travels on the per-context [CycleHistory], which both already share,
 * and renders also when that history is disabled (`historyN = 0`). Both run on the dispatcher driver thread; the state
 * is one volatile immutable value for safe publication anyway.
 *
 * @since Issue #1413 (Goal 9B Order 8)
 */
class SkippedTrainsNote {
	private data class State(
		val trainIds: List<String>,
		val silentCyclesInRow: Int
	)

	@Volatile
	private var state = State(trainIds = emptyList(), silentCyclesInRow = 0)

	/**
	 * Records one finished cycle.
	 *
	 * @param skippedTrainIds The trains whose NEXT SECTION the cycle message offered and for which no route request
	 *   was accepted; `null` when the cycle showed the model no message at all (an open-breaker skip, an
	 *   agent-creation failure), which keeps the trains of the last message.
	 * @param silent Whether the cycle gave no command at all (a silent cycle); a cycle that gave one resets the count.
	 */
	fun recordCycle(
		skippedTrainIds: Set<String>?,
		silent: Boolean
	) {
		val previous = state
		state =
			State(
				trainIds = skippedTrainIds?.sorted() ?: previous.trainIds,
				silentCyclesInRow = if (silent) previous.silentCyclesInRow + 1 else 0
			)
	}

	/** The number of trains the note names now (Issue #1624: the dock's "k trains skipped"). */
	val trainCount: Int get() = state.trainIds.size

	/** The note as a cycle-message block, or the empty string when every offered train had a route request accepted. */
	fun renderPromptBlock(): String {
		val current = state
		if (current.trainIds.isEmpty()) return ""
		return buildString {
			appendLine("=== TRAINS WITH NO ACCEPTED ROUTE REQUEST IN THE PREVIOUS CYCLE ===")
			appendLine("Their NEXT SECTION was offered and no route request was accepted for them:")
			current.trainIds.take(MAX_TRAIN_LINES).forEach { appendLine("- $it") }
			val more = current.trainIds.size - MAX_TRAIN_LINES
			if (more > 0) appendLine("and $more more")
			if (current.silentCyclesInRow > 0) {
				appendLine("Cycles in a row without any command: ${current.silentCyclesInRow}")
			}
		}
	}

	private companion object {
		/** The most train lines the note renders before "and n more". */
		const val MAX_TRAIN_LINES = 5
	}
}
