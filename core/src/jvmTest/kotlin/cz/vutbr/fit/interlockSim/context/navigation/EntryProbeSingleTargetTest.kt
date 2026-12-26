/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isNotEmpty
import cz.vutbr.fit.interlockSim.testutil.ArmNetworks
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.util.Resources
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.koin.core.component.get

/**
 * Tripwire of the SP3.1 ruling (#1456 Q1, Issue #1459): the `InOutWorker` entry probe is not a counted
 * automatic only while every InOut has **exactly one** entry target. In Java the entry route was
 * unique by construction (it followed the current switch lie); today the probe asks
 * [ReservationTargetDiscovery.findNextSemaphoresVia], a walk over every switch-legal branch, so
 * uniqueness is a property of each topology and is pinned here.
 *
 * The call is the one `reserveToAnyNextSemaphoreVia` makes for the worker: the InOut itself and its
 * outgoing section `TopologyNavigator.getNextTrackSection(inOut, null)`, the `next` the worker
 * computes at construction. Every network a control arm or an LLM arm runs is checked; the list is
 * [ArmNetworks.XML_PATHS], kept complete by a `:desktop-ui` guard (`ExampleRegistry`) and a
 * `:fast-sim` guard (`NativeExampleRegistry`).
 *
 * If an InOut ever has more than one target, the kernel's order makes the choice and its entry
 * reservation counts as `SAFETY_NET` until the translator names the entry target (Goal 9C, #1747). That is a
 * traffic-simulation-expert decision: do not widen this test to let it pass.
 */
@DisplayName("Every InOut of every arm network has exactly one entry target (#1456 Q1, Issue #1459)")
class EntryProbeSingleTargetTest : CommonKoinTestBase() {
	@ParameterizedTest(name = "{0}")
	@MethodSource("networks")
	fun `every InOut has exactly one target from findNextSemaphoresVia`(xmlPath: String) {
		val ctx = CommonTestFixtures.parseSimulationContext(Resources.read(xmlPath), get()).tracked()
		val navigator = ctx.getRoutingServices().getTopologyNavigator()
		val discovery = ReservationTargetDiscovery(navigator, ctx)
		val inOuts = ctx.getInOuts().sortedBy { it.name }

		val notSingle =
			inOuts.mapNotNull { inOut ->
				val next =
					requireNotNull(navigator.getNextTrackSection(inOut, null)) {
						"InOut ${inOut.name} of $xmlPath has no outgoing track section"
					}
				val targets = discovery.findNextSemaphoresVia(inOut, next)
				if (targets.size == 1) null else "${inOut.name} -> ${targets.map { it.toString() }}"
			}

		assertThat(inOuts, name = "InOuts of $xmlPath (the check must not be vacuous)").isNotEmpty()
		assertThat(notSingle, name = "InOuts of $xmlPath without exactly one entry target").isEmpty()
	}

	companion object {
		@JvmStatic
		fun networks(): List<String> = ArmNetworks.XML_PATHS
	}
}
