/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptPart
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * [this] without the active trains [hidden] (Issue #1637): the observation the NEXT SECTION offers are counted on
 * when the cycle message left those trains out. Active trains are cut from the end of the list, so the
 * same-tick dedup of the trains that stay is unchanged.
 */
internal fun DispatchObservation.withoutActiveTrains(hidden: Set<String>): DispatchObservation =
	if (hidden.isEmpty()) {
		this
	} else {
		copy(snapshot = snapshot.copy(trainPositions = snapshot.trainPositions.filterNot { it.trainId in hidden }))
	}

/**
 * Counts, per dynamic part with a cut rule ([PromptPart.CUT_PARTS]), the cycles whose message cut it (Issue #1637);
 * the run JSON's `promptPartCuts`. Thread-safe like the recorder's other counters.
 */
internal class PromptPartCutCounter {
	private val counts: Map<PromptPart, AtomicLong> =
		ConcurrentHashMap<PromptPart, AtomicLong>().apply { PromptPart.CUT_PARTS.forEach { put(it, AtomicLong(0L)) } }

	/** Counts one cycle that cut [parts]. */
	fun record(parts: Set<PromptPart>) {
		parts.forEach { counts[it]?.incrementAndGet() }
	}

	/** The counts by part name, every cuttable part present. */
	fun snapshot(): Map<String, Long> = PromptPart.CUT_PARTS.associate { it.name to counts.getValue(it).get() }
}
