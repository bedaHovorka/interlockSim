/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1461: the destination guard on the parsed Praha station (R1 (b)).
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isLessThan
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.util.cellsOfType
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The SP10 Praha seed 1 Train #8 case (Issue #1461 R1 (b); `SP10-praha-llm-dispatcher.md` (demand index) "What the
 * numbers say" item 3): the train runs to `N-Lib-2` and is routed at the home signal `S_60_4`, whose
 * candidates hold both `S3` (toward `N-Lib-1` only) and the platform signals `S6`/`S7` (toward
 * `N-Lib-2`). The LLM held a route to `S3`; the guard must refuse it while a platform toward the
 * exit is free, and admit it once none is.
 *
 * Everything comes from the parsed station: the candidate list and its order from the
 * interlocking's [cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery], the reachable
 * sets from [ShuntingLoop.exitsReachableBeyond], and "busy" from real `reservePath` calls of other
 * train ids, so the kernel says `available == false`: `S_4_8` → `S12` (opposite throat) holds the
 * `S6` platform, `S_4_8` → `S13` the `S7` platform. The two share the `S_4_8` throat, so with both
 * platforms busy `S6` is held from the neighbouring home signal instead (`S_60_8` → `S6`); `S_60_4`'s
 * route to `S3` stays free in every case. No simulation run, no LLM.
 *
 * Substitution recorded for the PR (allowed by the R1 ruling): `S_60_4` also lists `S6`, which leads
 * to `N-Lib-2` too and comes before `S7`, so the case "toward candidate available, pick `S7`" is
 * built with `S6` held by a blocker; with all platforms free the pick is `S6`.
 */
class PrahaDestinationGuardTest : CommonKoinTestBase() {
	private companion object {
		const val TRAIN = "Train #8"
		const val X = "S_60_4"
		const val DESTINATION = "N-Lib-2"
	}

	private lateinit var ctx: DefaultSimulationContext
	private lateinit var loop: ShuntingLoop
	private lateinit var semaphores: Map<String, DynamicRailSemaphore>

	private fun parse() {
		ctx = CommonTestFixtures.parseSimulationContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, get()).tracked()
		ctx.getInOuts()
		loop = ShuntingLoop(ctx, 600L, switchLegalPairsOnly = true)
		semaphores = ctx.getRailWayNetGrid().cellsOfType<DynamicRailSemaphore>().associateBy { it.name }
	}

	private fun block(
		blocker: String,
		from: String,
		to: String
	) {
		val result =
			ctx
				.getRoutingServices()
				.getPathReservationService()
				.reservePath(blocker, semaphores.getValue(from), semaphores.getValue(to))
		assertThat(result, name = "$blocker $from -> $to").isInstanceOf(ReservationResult.Success::class)
	}

	/** Train #8's input toward [X], built from the kernel's current answers. */
	private fun train8Input(): BlockInputObservation {
		val candidates =
			ctx
				.getRoutingServices()
				.getReservationTargetQuery()
				.findReservationTargetCandidates(semaphores.getValue(X), null)
				.map { it.toCandidateTarget() }
		val reachableVia =
			candidates
				.filter { it.kind == SeparatorKind.SEMAPHORE }
				.filter { DESTINATION in loop.exitsReachableBeyond(semaphores.getValue(it.name)) }
				.map { it.name }
				.toSet()
		return BlockInputObservation(
			blockId = "k-$X",
			towardSemaphoreName = X,
			state = TrackFacility.State.RESERVED,
			ownerTrainId = TRAIN,
			isApproachingThisInput = false,
			pathSetUpTowardThisInput = true,
			pathAlreadyExtendedBeyond = false,
			candidateTargets = candidates,
			destinationName = DESTINATION,
			destinationReachableVia = reachableVia
		)
	}

	private fun admits(
		input: BlockInputObservation,
		to: String
	) = RouteRequestAdmission.admits(listOf(input), emptyList(), TRAIN, X, to)

	@Test
	fun `the real topology lists S3 before the platforms toward N-Lib-2`() {
		parse()
		val names = train8Input().candidateTargets.map { it.name }

		assertThat(names).isEqualTo(listOf("S3", "S2", "S6", "S7"))
		assertThat(names.indexOf("S3")).isLessThan(names.indexOf("S7"))
		assertThat(loop.exitsReachableBeyond(semaphores.getValue("S3"))).isEqualTo(setOf("N-Lib-1"))
		assertThat(loop.exitsReachableBeyond(semaphores.getValue("S7"))).contains(DESTINATION)
		assertThat(train8Input().destinationReachableVia).isEqualTo(setOf("S6", "S7"))
	}

	/**
	 * All platforms free: the pick is `S6`, the first toward candidate. `S3` is refused naming `S6`, and
	 * `S7`, the other platform toward the exit, is admitted: a model that picks it is never refused.
	 */
	@Test
	fun `with every platform free S3 is refused naming S6 and S7 is admitted`() {
		parse()
		val input = train8Input()

		val refusal = admits(input, "S3")

		assertThat(input.candidateTargets.all { it.available }).isEqualTo(true)
		assertThat(ReservationTargetPolicy.eligibleTarget(input)).isEqualTo("S6")
		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TARGET_NOT_TOWARD_OWN_EXIT)
		assertThat(refusal!!.denial.alternatives).isEqualTo(listOf("S6"))
		assertThat(admits(input, "S6")).isNull()
		assertThat(admits(input, "S7")).isNull()
	}

	@Test
	fun `case 1 - S3 is refused toward a free platform to the own exit`() {
		parse()
		block("Blocker S6", "S_4_8", "S12")
		val input = train8Input()

		val refusal = admits(input, "S3")

		assertThat(input.candidateTargets.single { it.name == "S6" }.available).isEqualTo(false)
		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.TARGET_NOT_TOWARD_OWN_EXIT)
		assertThat(refusal!!.denial.alternatives).isEqualTo(listOf("S7"))
		assertThat(admits(input, "S7")).isNull()
		assertThat(input.chosenTargetName()).isEqualTo("S7")
		assertThat(ReservationTargetPolicy.eligibleTarget(input)).isEqualTo("S7")
	}

	@Test
	fun `case 2 - with every platform toward the own exit busy S3 is admitted`() {
		parse()
		block("Blocker S7", "S_4_8", "S13")
		block("Blocker S6", "S_60_8", "S6")
		val input = train8Input()

		assertThat(input.candidateTargets.filter { it.name in setOf("S6", "S7") }.map { it.available })
			.isEqualTo(listOf(false, false))
		assertThat(admits(input, "S3")).isNull()
		assertThat(input.chosenTargetName()).isEqualTo("S3")
		assertThat(admits(input, "S7")).isNull()
	}
}
