/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.agents.NextHopOutcome
import cz.vutbr.fit.interlockSim.dispatcher.agents.NextHopResolver
import cz.vutbr.fit.interlockSim.dispatcher.agents.V2NextHopVia
import cz.vutbr.fit.interlockSim.sim.ControlStepListener
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.runWithItsDispatcher
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Ruling D2 on #1639 (traffic-simulation-expert, 2026-12-16, `1630-judge-ruling`): every V2 NEXT SECTION line offers
 * a call the pre-check accepts on that cycle's snapshot. Where more than one route from the train's origin reaches
 * the target, a line with no `via` is refused `AMBIGUOUS_TARGET` (ADR part 2 §2.3: no tie is broken by cost), so the
 * line names the key alias of the resolver's route ([V2NextHopVia]).
 *
 * The trains are moved by each station's rule-based control arm (no model is called); at every control step, after
 * the step's snapshot is published, each offered hop's call `set_route(train, target, via)` is run through
 * [CommandTranslator.preCheck] with the station's route table, the check a V2 tool runs. On `cervenyUjezd` and on
 * the low-traffic `prahaHlavniNadrazi` (8 trains) the hops of a 600 s run are checked; Praha must offer at least one
 * hop with a `via`, so the check is not vacuous there.
 */
@Tag("integration-test")
class V2NextSectionHintPreCheckTest : KoinTestBase() {
	private companion object {
		const val END_TIME: String = "600"
		const val SEED: String = "1366"
	}

	override fun getTestModule(): Module = testModuleFull

	/** The refused hop calls of one run and the number of hops that named a `via`. */
	private data class HopCheck(
		val refused: List<String>,
		val hops: Int,
		val hopsWithVia: Int
	)

	private fun checkHops(example: String): HopCheck {
		val factory = get<ExampleRegistry>().examples.getValue(example)
		val ctx = (factory(get(), arrayOf("example", example, END_TIME, SEED)) as DefaultSimulationContext).tracked()
		val loop = ctx.mainProcess as ShuntingLoop
		val table = buildRouteTable(ctx)
		val refused = mutableListOf<String>()
		var hops = 0
		var hopsWithVia = 0
		val wired = loop.controlStepListener
		loop.controlStepListener =
			ControlStepListener {
				val snapshot = loop.latestDispatchLoopSnapshot()
				val observation =
					DispatchObservation(
						snapshot = snapshot.snapshot,
						unapprovedTrains = snapshot.queuedTrains,
						innerBlockInputs = snapshot.innerBlockInputs,
						outerBlockInputs = snapshot.outerBlockInputs
					)
				NextHopResolver.offeredNextHopOutcomes(observation).forEach { (train, outcome) ->
					if (outcome !is NextHopOutcome.Hop) return@forEach
					hops++
					val via = V2NextHopVia.of(train, outcome, snapshot, table)
					if (via != null) hopsWithVia++
					val call = HighLevelCommand.SetRoute(train, outcome.toTargetName, via)
					CommandTranslator.preCheck(snapshot, table, call)?.let {
						refused += "tick ${snapshot.tick} $call: ${it.denial.code} ${it.denial.detail} ${it.denial.alternatives}"
					}
				}
				wired?.onControlStep()
			}
		ctx.runWithItsDispatcher()
		return HopCheck(refused, hops, hopsWithVia)
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `every NEXT SECTION hop on cervenyUjezd passes the pre-check`() {
		val check = checkHops(ExampleNames.CERVENY_UJEZD)

		assertThat(check.hops, name = "hops offered").isGreaterThan(0)
		assertThat(check.refused, name = "refused hop calls").isEmpty()
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `every NEXT SECTION hop on low-traffic Praha passes the pre-check, an ambiguous one with via`() {
		val check = checkHops(ExampleNames.PRAHA_HLAVNI_NADRAZI)

		assertThat(check.refused, name = "refused hop calls").isEmpty()
		assertThat(check.hopsWithVia, name = "hops with a via (of ${check.hops})").isGreaterThan(0)
	}
}
