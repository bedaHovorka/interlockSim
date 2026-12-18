/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.context.NoOpSimulationController
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.dispatcherRuntimeOrNull
import cz.vutbr.fit.interlockSim.dispatcher.runWithDispatcher

/**
 * Runs this example context as a host does (Issue #1585): its published dispatcher runtime starts before
 * `run([controller])` and stops after it. A test that runs a wired example with a plain `run()` starts no dispatcher
 * thread, and the lock-stepped console arm would then wait at its first control step for a cycle that never comes.
 */
fun SimulationContext.runWithItsDispatcher(controller: SimulationController = NoOpSimulationController) =
	runWithDispatcher(scope.dispatcherRuntimeOrNull()) { run(controller) }
