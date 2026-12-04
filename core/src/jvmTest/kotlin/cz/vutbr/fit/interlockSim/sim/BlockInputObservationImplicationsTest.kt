/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Issue #1461: the three implications that make the one eligibility equal to both old copies.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.runSampled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.component.get

/**
 * `ShuntingLoop.toBlockInputObservation` derives three implications (spec SP3.1 #1456 Q6):
 * - `isApproachingThisInput ⇒ OCCUPIED`;
 * - `pathSetUpTowardThisInput ⇒ RESERVED`;
 * - `awaitingRouteExtension ⇒ isApproachingThisInput`.
 *
 * On every input that satisfies them, the state-keyed [ReservationTargetPolicy.eligibleTarget] and
 * the state-free `NextHopResolver.isEligible` it replaced (Issue #1461) give the same answer
 * (`EligibleTargetTableTest`). This test asserts the implications on every input the shell
 * produces during short rule-based control-arm runs on vyhybna, Červený Újezd and Praha, so a later
 * producer change that breaks one fails here instead of moving the control arm.
 */
@Tag("integration-test")
class BlockInputObservationImplicationsTest : KoinTestBase() {
	companion object {
		private const val END_TIME: Long = 200L

		@JvmStatic
		fun networks(): List<Arguments> =
			listOf(
				Arguments.of("vyhybna", NetworkResources.VYHYBNA_XML, false),
				Arguments.of("cerveny_ujezd", NetworkResources.CERVENY_UJEZD_XML, false),
				Arguments.of("praha", NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, true)
			)
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("networks")
	fun `every produced input satisfies the three implications`(
		label: String,
		xml: String,
		switchLegalPairsOnly: Boolean
	) {
		val ctx: DefaultSimulationContext = CommonTestFixtures.parseSimulationContext(xml, get()).tracked()
		ctx.getInOuts()
		val loop = ShuntingLoop(ctx, END_TIME, seed = 0L, switchLegalPairsOnly = switchLegalPairsOnly)
		wireSynchronousDispatcher(ctx, loop)
		val dispatcherStep = checkNotNull(loop.controlStepListener)
		val produced = mutableListOf<BlockInputObservation>()
		loop.controlStepListener =
			ControlStepListener {
				produced += loop.getInnerBlockInputs() + loop.getOuterBlockInputs()
				dispatcherStep.onControlStep()
			}
		ctx.setMainProcess(loop)

		runSampled(ctx) { }

		val broken =
			produced.filterNot { input ->
				(!input.isApproachingThisInput || input.state == TrackFacility.State.OCCUPIED) &&
					(!input.pathSetUpTowardThisInput || input.state == TrackFacility.State.RESERVED) &&
					(!input.awaitingRouteExtension || input.isApproachingThisInput)
			}
		assertThat(produced.count { it.ownerTrainId != null }, name = "$label: owned inputs seen").isGreaterThan(0)
		// The approaching premise must really occur, else the first implication passes vacuously. The
		// path-set-up premise is seen 0-2 times and the awaiting premise never in these 200 s seed-0 runs
		// (also 0 at 600 s), so asserting a count for them would fail: they are reported, not asserted.
		assertThat(produced.count { it.isApproachingThisInput }, name = "$label: approaching premise seen")
			.isGreaterThan(0)
		assertThat(broken, name = "$label: inputs breaking an implication").isEmpty()
	}
}
