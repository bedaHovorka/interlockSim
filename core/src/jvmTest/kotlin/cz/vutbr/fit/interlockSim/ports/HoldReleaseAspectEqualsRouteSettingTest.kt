/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.separatorName
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.component.get

/**
 * Issue #1578: the aspect a hold release gives a signal ([EnvHoldWorld.reclearForRoute]) equals the aspect the
 * route-setting code (`RouteSignalConfigurator`) gives it for the same route, on every signal of the example
 * stations (the signals compared are those between consecutive blocks of the route; semaphore-START boundaries
 * carry no aspect to compare and are not compared).
 *
 * For every ordered pair of InOuts of a station, the route between them is reserved for a train of its own. Every
 * semaphore between two consecutive blocks of the route then shows the route-setting aspect (a proceed aspect when
 * it faces the movement, STOP when the route passes it from behind). Each of them is held (set to STOP on behalf of
 * the train, as a hold install does) and released again through [EnvHoldWorld.reclearForRoute]; the aspect it shows
 * afterwards must be the route-setting one. The route is unregistered before the next pair.
 */
@Tag("integration-test")
class HoldReleaseAspectEqualsRouteSettingTest : CommonKoinTestBase() {
	@ParameterizedTest(name = "{0}")
	@MethodSource("stations")
	fun `a hold release gives every signal of a route the aspect route setting gave it`(
		name: String,
		xml: String
	) {
		val ctx = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		val (compared, mismatches) = compareOnEveryRoute(ctx)

		assertThat(compared, name = "signals compared on $name (the check must not be vacuous)").isGreaterThan(0)
		assertThat(mismatches, name = "signals on $name whose hold-release aspect differs").isEmpty()
	}

	/**
	 * Reserves every InOut-to-InOut route of [ctx] in turn and compares, for each semaphore between two consecutive
	 * blocks of the route, the route-setting aspect with the hold-release aspect. Returns the number of signals
	 * compared and a label for each one whose aspects differ.
	 */
	private fun compareOnEveryRoute(ctx: DefaultSimulationContext): Pair<Int, List<String>> {
		val service = ctx.getRoutingServices().getPathReservationService()
		val actuator = DefaultNetworkActuatorPort(ctx)
		val world = EnvHoldWorld(ctx, { emptyList() }, actuator)
		val inOuts = ctx.getInOuts().map { ctx.toDynamic(it) }
		val mismatches = mutableListOf<String>()
		var compared = 0
		for (from in inOuts) {
			for (to in inOuts) {
				if (from === to) continue
				val train = "T-${separatorName(from)}-${separatorName(to)}"
				val result = service.reservePath(train, from, to)
				if (result !is PathReservationService.ReservationResult.Success) continue
				val signals = boundarySemaphores(result.reservedBlocks)
				val routeAspects = signals.associateWith { it.signal }
				for (signal in signals) {
					actuator.setSignalAspect(signal.name, Signal.STOP, train)
					world.reclearForRoute(train, signal.name)
					compared++
					if (signal.signal != routeAspects.getValue(signal)) {
						mismatches += "${separatorName(from)} -> ${separatorName(to)}: ${signal.name} route " +
							"${routeAspects.getValue(signal)}, hold release ${signal.signal}"
					}
				}
				service.unregister(train)
			}
		}
		return compared to mismatches
	}

	/** The named semaphores between two consecutive blocks of [blocks], in route order. */
	private fun boundarySemaphores(blocks: List<DynamicTrackBlock>): List<DynamicRailSemaphore> =
		blocks
			.zipWithNext()
			.flatMap { (current, next) ->
				current.ends().filterIsInstance<DynamicRailSemaphore>().filter { it in next.ends() }
			}.filter { it.name.isNotBlank() }
			.distinct()

	companion object {
		@JvmStatic
		fun stations(): List<Array<Any>> =
			listOf(
				arrayOf("shuntingLoop (vyhybna)", NetworkResources.VYHYBNA_XML),
				arrayOf("cervenyUjezd", NetworkResources.CERVENY_UJEZD_XML),
				arrayOf("praha", NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML)
			)
	}
}
