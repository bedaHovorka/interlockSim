/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim.metrics

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.context.navigation.buildConflictingRoutesView
import cz.vutbr.fit.interlockSim.ports.ConflictingRoutesView
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Wire the R40 count (Issue #1616) of [env]: build the conflicting-routes view through its public entry
 * ([buildConflictingRoutesView], Issue #1592), feed a [ConflictOverlapCounter] from the kernel's block events
 * ([SimulationEnvironment.onBlockEvent]: `BlockReserved`, `BlockReleased`, `OccupancySet`, `OccupancyCleared`) and
 * record it on the run's metrics ([MetricsCollectionService.recordConflictOverlaps]), so every run JSON of the run
 * holds the count.
 *
 * Call it explicitly at wiring, on the thread that builds the context, before `run()` and before any dispatcher or
 * routing thread starts (the thread contract of [buildConflictingRoutesView]). Every arm that writes a run JSON calls
 * it from its wiring: `wireSynchronousDispatcher`, `wireInlineCommandSource`, and in `:desktop-ui` the agent-stack
 * wiring, every example context (`ExampleRegistry.withExampleContext`) and the `sim` mode (`Main.runSimulationContext`).
 * A second call on one context does nothing. A call after the run started records nothing (its listener is dropped).
 * A network with no not-enforced pair and no crossing section pair records 0.
 *
 * The count never acts: it only reads events, so no outcome changes. A derivation error of the view is logged and the
 * run records no count (absent, "not recorded"), rather than failing a run the count only observes.
 */
fun wireConflictOverlapCount(env: SimulationEnvironment) {
	val metrics = env.getMetricsServices().getMetricsCollectionService()
	if (metrics.hasConflictOverlaps()) return
	val view =
		try {
			buildConflictingRoutesView(env)
		} catch (e: IllegalStateException) {
			logger.warn(e) { "R40 count not recorded: the conflicting-routes view could not be derived: ${e.message}" }
			return
		}
	val counter = conflictOverlapCounterOf(view)
	val sectionIdOf = sectionIdsOf(env)
	val accepted =
		env.onBlockEvent { event ->
			val section = sectionIdOf[event.block] ?: return@onBlockEvent
			when (event) {
				is BlockEvent.BlockReserved -> counter.onReserved(section, event.trainId, event.time)
				is BlockEvent.BlockReleased -> counter.onReleased(section, event.trainId, event.time)
				is BlockEvent.OccupancySet -> counter.onOccupied(section, event.time)
				is BlockEvent.OccupancyCleared -> counter.onCleared(section, event.time)
				is BlockEvent.ReservationConflictDetected -> Unit
			}
		}
	if (!accepted) {
		// The run has started: the counter would see no event, so a recorded 0 would be a false measurement.
		logger.warn { "R40 count not recorded: it was wired after the run started" }
		return
	}
	metrics.recordConflictOverlaps(counter)
}

/** The counter of [view]: its not-enforced pairs with their routes' sections, and every crossing section pair. */
internal fun conflictOverlapCounterOf(view: ConflictingRoutesView): ConflictOverlapCounter =
	ConflictOverlapCounter(
		routeSections = view.routeSectionIds,
		notEnforcedPairs = view.notEnforcedRows.map { it.routeA to it.routeB },
		crossingPairs = view.rows.flatMap { it.crossings }.distinct(),
		routeEnds = view.routeEnds
	)
