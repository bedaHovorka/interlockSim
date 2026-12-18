/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import cz.vutbr.fit.interlockSim.exceptions.runFailureOf

/**
 * The [FirstRunEnd] of each run of one context (Issue #1586): a run records into the value [prepare] handed out
 * before it, or into a fresh one; a second run of the same context (tests) never reuses a value a run used.
 * Its own file: `DefaultSimulationContext` is at the detekt `LargeClass` limit.
 */
internal class RunEndSlot {
	/** The end cause of the current or latest run. */
	@kotlin.concurrent.Volatile
	var current: FirstRunEnd = FirstRunEnd()
		private set

	/** Whether a run used [current] already: the next run then starts on a fresh value. */
	@kotlin.concurrent.Volatile
	private var used: Boolean = false

	/** A fresh value for the next run, handed to its owner before the run starts. */
	fun prepare(): FirstRunEnd {
		val fresh = FirstRunEnd()
		current = fresh
		used = false
		return fresh
	}

	/**
	 * Runs [run] as one run and records how it returned (the last writer: a cause written during the run stays): the
	 * run ended on its own, or with the run failure it threw ([runFailureOf]), which is rethrown.
	 */
	@Suppress("TooGenericExceptionCaught") // rethrown: only recorded here
	fun recordRun(run: () -> Unit) {
		if (used) current = FirstRunEnd()
		used = true
		val end = current
		try {
			run()
			end.record(HostRunEnd.ended(null))
		} catch (t: Throwable) {
			end.record(HostRunEnd.ended(runFailureOf(t)))
			throw t
		}
	}
}
