/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.buildConflictingRoutesView
import cz.vutbr.fit.interlockSim.context.navigation.throughRouteCapacityOf
import cz.vutbr.fit.interlockSim.dispatcher.publish
import cz.vutbr.fit.interlockSim.dispatcher.publishedOrNull
import cz.vutbr.fit.interlockSim.gui.entrySignalNotices
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.ports.ConflictingRoutesView
import cz.vutbr.fit.interlockSim.ports.ThroughRouteCapacity
import cz.vutbr.fit.interlockSim.sim.Generator
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.sim.metrics.wireConflictOverlapCount
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * What the user must know about a layout from a file at the start of its run (Issue #1955). It stays with the context,
 * so a Start again, which builds a fresh context, shows it too.
 *
 * @property noDispatcherReasons why no dispatcher sets routes in this run; empty when the run has one
 * @property notices limits of the layout for the Warnings tab, with or without a dispatcher
 */
internal data class FileRunFindings(
	val noDispatcherReasons: List<String>,
	val notices: List<String>
)

/** The findings of a context that [FileRunWiring] prepared; `null` for every other context. */
internal fun fileRunFindingsOf(context: SimulationContext): FileRunFindings? =
	(context as? DefaultSimulationContext)?.scope?.publishedOrNull<FileRunFindings>()

/**
 * Gives a layout from a file the rule-based dispatcher of the GUI examples, when the layout fits it (Issue #1955). Both
 * file starts use it: `simgui <file>` and Simulation, Start...; the mode `sim` does not.
 *
 * The dispatcher only asks for routes: the interlocking still checks that a route is free and locks it before a signal
 * clears, for an unknown layout as for a bundled one. Not covered, as for the bundled layouts: tracks that cross
 * without a common switch (limitation B6, a notice names them) and flank protection (B2). A layout that does not fit runs without a dispatcher.
 */
internal object FileRunWiring {
	/** A run from a file has no end time (owner, 2026-12-30): the loop only compares it with the simulation time. */
	const val NO_END_TIME: Long = Long.MAX_VALUE

	/**
	 * Wires [context] and publishes its [FileRunFindings]. Shows nothing, so call it off the event dispatch thread, on
	 * the thread that builds the context, before the run. [capacityOf] and [conflictsOf] are test seams.
	 * Does nothing for a context that is no [DefaultSimulationContext]. Closes [context] when the wiring itself fails.
	 */
	fun wire(
		context: SimulationContext,
		registry: ExampleRegistry,
		capacityOf: (DefaultSimulationContext) -> ThroughRouteCapacity = {
			throughRouteCapacityOf(it, Generator.TRAIN_LENGTH_METRES, emptySet())
		},
		conflictsOf: (DefaultSimulationContext) -> ConflictingRoutesView = { buildConflictingRoutesView(it) }
	) {
		if (context !is DefaultSimulationContext) return
		try {
			wireLoop(context, registry, capacityOf, conflictsOf)
		} catch (e: Exception) {
			context.close()
			throw e
		}
	}

	private fun wireLoop(
		context: DefaultSimulationContext,
		registry: ExampleRegistry,
		capacityOf: (DefaultSimulationContext) -> ThroughRouteCapacity,
		conflictsOf: (DefaultSimulationContext) -> ConflictingRoutesView
	) {
		context.getInOuts() // creates the dynamic elements that every check below reads
		val fit = fitOf(context, capacityOf)
		if (fit.reasons.isEmpty()) {
			registry.wireGuiLoop(
				context,
				NO_END_TIME,
				ExampleRegistry.LoopTraffic(
					maxConcurrentTrains = fit.usableTracks,
					seed = 0L,
					maxTrains = null,
					switchLegalPairsOnly = true
				)
			)
		} else {
			logger.warn { "No dispatcher for this layout: ${fit.reasons.joinToString("; ")}" }
		}
		// Issue #1616: the GUI run writes a run JSON, so every start of a file gets the count.
		wireConflictOverlapCount(context)
		val notices = entrySignalNotices(context) + crossingNotices(context, conflictsOf)
		context.scope.publish(FileRunFindings(fit.reasons, notices))
	}

	/** Why the layout does not fit the dispatcher, and how many station tracks its trains can use. */
	private class Fit(
		val reasons: List<String>,
		val usableTracks: Int = 0
	)

	// A layout from a file is unknown: a check that fails in any way must not stop a start that works without it.
	private fun fitOf(
		context: DefaultSimulationContext,
		capacityOf: (DefaultSimulationContext) -> ThroughRouteCapacity
	): Fit =
		try {
			val station = Station.from(context)
			val issues = ShuntingLoop.compatibilityIssues(station) + repeatedNames(station)
			if (issues.isEmpty()) routeFitOf(context, capacityOf) else Fit(issues)
		} catch (e: Exception) {
			logger.warn(e) { "The layout check failed" }
			Fit(listOf("the layout could not be checked: ${e.message}"))
		}

	/** The capacity view and the observations key signals and InOuts by name, so two of them with one name collapse into one for the run. */
	private fun repeatedNames(station: Station): List<String> =
		(station.signals.map { it.name } + station.inOuts.map { it.name })
			.groupingBy { it }
			.eachCount()
			.filterValues { it > 1 }
			.map { (name, count) ->
				"the name '$name' is used by $count signals or InOuts, and the dispatcher needs unique names"
			}

	/** The routes of the pairs that the train generator draws: one InOut of each side, with a switch-legal route. */
	private fun routeFitOf(
		context: DefaultSimulationContext,
		capacityOf: (DefaultSimulationContext) -> ThroughRouteCapacity
	): Fit {
		val inOuts = context.getInOuts().toList()
		val finder = context.getRouteFinder()
		val drawable =
			inOuts
				.flatMap { from -> inOuts.filter { it.getOrientation() != from.getOrientation() }.map { from to it } }
				.filter { (from, to) -> finder.isRouteAvailable(from.staticRef, to.staticRef, context) }
		if (drawable.isEmpty()) {
			return Fit(
				listOf(
					"no route was found from an InOut on one side to an InOut on the other side with the switches as drawn, " +
						"or the layout is too large to search"
				)
			)
		}
		val capacity = capacityOf(context)
		val usable = drawable.associateWith { (from, to) -> usableTracks(capacity, from, to) }
		return Fit(
			reasons =
				usable.filterValues { it.isEmpty() }.keys.map { (from, to) ->
					"no route from ${from.name} to ${to.name} passes a station track that is long enough for a train of " +
						"${Generator.TRAIN_LENGTH_METRES.toInt()} m"
				},
			usableTracks =
				usable.values
					.flatten()
					.toSet()
					.size
		)
	}

	private fun usableTracks(
		capacity: ThroughRouteCapacity,
		from: DynamicInOut,
		to: DynamicInOut
	): List<String> {
		val reachable = capacity.pairOf(from.name, to.name)?.reachableStationTracks.orEmpty()
		return capacity.stationTracks
			.filter { it.name in reachable && it.usableLengthMetres >= capacity.trainLengthMetres }
			.map { it.name }
	}

	/**
	 * The tracks that cross without a common switch: the interlocking can grant both routes at once (limitation B6,
	 * Issue #1540), so the user must know. Each crossing once, by the grid ends of its two tracks.
	 */
	private fun crossingNotices(
		context: DefaultSimulationContext,
		conflictsOf: (DefaultSimulationContext) -> ConflictingRoutesView
	): List<String> =
		try {
			conflictsOf(context)
				.notEnforcedRows
				.flatMap { it.crossings }
				.distinct()
				.map {
					"Track ${it.firstSectionId} crosses track ${it.secondSectionId} without a common switch. The interlocking " +
						"can set routes over both at the same time, and the program does not report two trains on the crossing."
				}
		} catch (e: Exception) {
			logger.warn(e) { "The crossing tracks could not be checked" }
			listOf("The check for crossing tracks failed, so this layout can have crossings without protection: ${e.message}")
		}
}
