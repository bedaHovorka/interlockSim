/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.di.interlockSimModule
import cz.vutbr.fit.interlockSim.sim.LoopProcess
import cz.vutbr.fit.interlockSim.testutil.FaultInjectionProcessFixture
import cz.vutbr.fit.interlockSim.testutil.StallingProcessFixture
import org.koin.core.context.startKoin
import org.koin.mp.KoinPlatform.getKoin

/**
 * The child JVM of `WatchdogProcessExitChildJvmTest` (Issue #1485): it runs the `multiTrainLoop` example with a main
 * process that starts a process spinning without suspending at [SPIN_AT] (`FaultInjectionProcessFixture.spinAt`),
 * through `Main.runExampleContext` with the CLI's process exit. Neither cancellation nor kDisco's `stop()` ends that
 * spin, so only the watchdog's grace path ends the process: the minimal run JSON, then exit code 3. The watchdog
 * settings and the runs root come from `-Dinterlocksim.dispatcher.*`, as in an `aiSweep` child.
 *
 * Never call [main] in a test JVM: it does not return.
 */
object WatchdogSpinChildMain {
	/** Simulated time at which the body starts to spin. */
	const val SPIN_AT = 5.0

	@JvmStatic
	fun main(args: Array<String>) {
		startKoin { modules(interlockSimModule) }
		val example = ExampleNames.MULTI_TRAIN_LOOP
		val factory = checkNotNull(getKoin().get<ExampleRegistry>().examples[example]) { "$example not registered" }
		val context =
			factory(getKoin().get<SimulationContextFactory>(), arrayOf("example", example, END_TIME)) as DefaultSimulationContext
		context.setMainProcess(StallStartingMainProcess(FaultInjectionProcessFixture.spinAt(SPIN_AT)))
		val outcome = Main().runExampleContext(context, END_TIME.toDouble(), example, PROCESS_EXIT)
		// Reached only if the watchdog did not end the process: a distinct code the test reports.
		System.err.println("Watchdog child: the run returned with $outcome")
		kotlin.system.exitProcess(UNEXPECTED_RETURN_EXIT_CODE)
	}

	private const val END_TIME = "600"

	/** The child's exit code when the run returned, which the spin must not allow. */
	const val UNEXPECTED_RETURN_EXIT_CODE = 42
}

/** A main process that starts [stall] and then idles (Issue #1485): the stalling process stops simulated time. */
internal class StallStartingMainProcess(
	private val stall: StallingProcessFixture
) : LoopProcess() {
	override suspend fun startAction() {
		activate(stall)
	}

	override suspend fun iteration() {
		// Nothing to do: the stalling process stops the run.
	}

	override suspend fun interLoopSleep() {
		hold(1.0)
	}
}
