/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.Main
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.dispatcher.DispatcherRunConfig
import cz.vutbr.fit.interlockSim.dispatcher.planner.DefaultRunSnapshotStore
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunSnapshot
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.nio.file.Path

/**
 * The horizon of a run of an LLM example on a closed Ollama port. The LLM arms are paced to a multiple of real
 * time, so their horizon is wall time: use this one in a test that reads only identities and end causes, and do
 * not raise it without a need (Issue #1821).
 */
internal const val PACED_LLM_HORIZON = "10"

/**
 * Runs the context [build] makes as `example` mode does, with [runsRoot] as the runs root, and returns the one run
 * JSON written. [build] runs with the runs root already set, because the run configuration reads it then.
 */
internal fun KoinComponent.runExampleAndReadJson(
	runsRoot: Path,
	example: String,
	horizon: String,
	build: () -> DefaultSimulationContext
): DispatcherRunSnapshot {
	val previous = System.getProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
	System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, runsRoot.toString())
	try {
		get<Main>().runExampleContext(build(), horizon.toDouble(), example)
	} finally {
		if (previous == null) {
			System.clearProperty(DispatcherRunConfig.PROP_RUNS_ROOT)
		} else {
			System.setProperty(DispatcherRunConfig.PROP_RUNS_ROOT, previous)
		}
	}
	return DefaultRunSnapshotStore(runsRoot).readAll(runsRoot).single()
}
