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
import cz.vutbr.fit.interlockSim.testutil.FirstTrainOwnershipConflict
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.NavigationDecoratingContext
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.prepareShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.runSampled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.component.get
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * `ShuntingLoop.toBlockInputObservation` derives these implications (spec SP3.1 #1456 Q6):
 * - `isApproachingThisInput ⇒ OCCUPIED`;
 * - `pathSetUpTowardThisInput ⇒ RESERVED`;
 * - `awaitingRouteExtension ⇒ isApproachingThisInput`;
 * - `awaitingRouteExtension ⇒ destinationReachableVia` is empty.
 *
 * The three state implications hold by construction in `ShuntingLoop.toBlockInputObservation` (each
 * premise's definition conjoins its conclusion), and `destinationReachableViaFor` empties
 * `destinationReachableVia` while awaiting an extension (#1244). This test pins them against a later
 * producer change, with every premise really reached: approaching on all three networks, path-set-up
 * on Červený Újezd (200 s, seed 0), and awaiting-extension through the Issue #1244 ownership-conflict
 * stall on vyhybna. `EligibleTargetTableTest` covers the rule itself on all 144 input rows.
 */
@Tag("integration-test")
class BlockInputObservationImplicationsTest : KoinTestBase() {
	companion object {
		private const val END_TIME: Long = 200L

		@JvmStatic
		fun networks(): List<Arguments> =
			listOf(
				Arguments.of("vyhybna", NetworkResources.VYHYBNA_XML, false, false),
				Arguments.of("cerveny_ujezd", NetworkResources.CERVENY_UJEZD_XML, false, true),
				Arguments.of("praha", NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML, true, false)
			)

		/** The four implications; `true` when [input] satisfies all of them. */
		private fun satisfiesImplications(input: BlockInputObservation): Boolean =
			(!input.isApproachingThisInput || input.state == TrackFacility.State.OCCUPIED) &&
				(!input.pathSetUpTowardThisInput || input.state == TrackFacility.State.RESERVED) &&
				(!input.awaitingRouteExtension || input.isApproachingThisInput) &&
				(!input.awaitingRouteExtension || input.destinationReachableVia.isEmpty())
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("networks")
	fun `every produced input satisfies the three implications`(
		label: String,
		xml: String,
		switchLegalPairsOnly: Boolean,
		pathSetUpMustOccur: Boolean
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

		val broken = produced.filterNot(::satisfiesImplications)
		assertThat(produced.count { it.ownerTrainId != null }, name = "$label: owned inputs seen").isGreaterThan(0)
		assertThat(produced.count { it.isApproachingThisInput }, name = "$label: approaching premise seen")
			.isGreaterThan(0)
		if (pathSetUpMustOccur) {
			assertThat(produced.count { it.pathSetUpTowardThisInput }, name = "$label: path-set-up premise seen")
				.isGreaterThan(0)
		}
		assertThat(broken, name = "$label: inputs breaking an implication").isEmpty()
	}

	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `an awaiting-extension input satisfies the implications`() {
		// The run Issue1244AwaitingExtensionSignalFlapTest builds: the first train's navigation refuses
		// with OwnershipConflict, so its input awaits a route extension.
		val context = loadVyhybnaContext()
		context.getInOuts()
		val stall = FirstTrainOwnershipConflict(context.getRoutingServices().getTrainNavigationService())
		val errors = CopyOnWriteArrayList<Throwable>()
		val conflictEnv = NavigationDecoratingContext(context, stall.navigation) { errors.add(it) }
		val loop = prepareShuntingLoop(context, 400L, env = conflictEnv)
		val wired = loop.controlStepListener
		val produced = mutableListOf<BlockInputObservation>()
		loop.controlStepListener =
			ControlStepListener {
				produced += loop.getInnerBlockInputs() + loop.getOuterBlockInputs()
				wired?.onControlStep()
			}

		context.run()

		val awaiting = produced.filter { it.awaitingRouteExtension }
		assertThat(awaiting.size, name = "awaiting premise seen").isGreaterThan(0)
		assertThat(produced.filterNot(::satisfiesImplications), name = "inputs breaking an implication").isEmpty()
		assertThat(awaiting.filter { it.heldRouteEndName == null }, name = "awaiting inputs without a held end")
			.isEmpty()
	}
}
