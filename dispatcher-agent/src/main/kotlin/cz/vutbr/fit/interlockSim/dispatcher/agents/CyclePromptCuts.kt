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

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The dynamic prompt parts that ONE dispatcher cycle's message cut to their budget (Issue #1637, SP11.6), and the
 * active trains a cut left out of it.
 *
 * A coroutine-context element, like `OllamaCycleReplies`: `KoogAgentPlanAdapter` installs a fresh instance around
 * each cycle's inference, and `KoogDispatchAgentImpl` records its cuts on it while it builds the cycle message. The
 * adapter counts the cut parts into the run JSON (`promptPartCuts`) and leaves the hidden trains out of the
 * NEXT SECTION offers it counts: a train the message did not show was offered nothing. A message built outside a
 * cycle finds none and records nothing.
 */
class CyclePromptCuts : AbstractCoroutineContextElement(Key) {
	/** The context key of [CyclePromptCuts]. */
	companion object Key : CoroutineContext.Key<CyclePromptCuts>

	private val parts = ConcurrentHashMap.newKeySet<PromptPart>()
	private val hidden = ConcurrentHashMap.newKeySet<String>()

	/** The parts the cycle's message cut. */
	val cutParts: Set<PromptPart>
		get() = parts.toSet()

	/** The active trains the cycle's message left out. */
	val hiddenActiveTrainIds: Set<String>
		get() = hidden.toSet()

	/** Records that [part] was cut, leaving out the active trains [hiddenActiveTrainIds]. */
	fun record(
		part: PromptPart,
		hiddenActiveTrainIds: Collection<String> = emptyList()
	) {
		parts.add(part)
		hidden.addAll(hiddenActiveTrainIds)
	}
}
