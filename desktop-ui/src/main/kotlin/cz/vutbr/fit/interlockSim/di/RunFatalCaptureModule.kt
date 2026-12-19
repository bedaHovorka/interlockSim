/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.di

import cz.vutbr.fit.interlockSim.RunFatalCapture
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.dsl.onClose

/**
 * The run-scoped FATAL capture (Issue #1625): one [RunFatalCapture] per simulation context, `scoped` -- never
 * `single`, a run's count must not leak into another run -- and detached from the root logger when the context's
 * scope closes. The run starts it; its run JSON reads it.
 */
val runFatalCaptureModule: Module =
	module {
		scope<DefaultSimulationContext> {
			scoped { RunFatalCapture() } onClose { it?.stop() }
		}
	}
