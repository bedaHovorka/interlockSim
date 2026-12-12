/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.fastsim

import cz.vutbr.fit.interlockSim.testutil.ArmNetworks
import cz.vutbr.fit.interlockSim.util.Resources
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Guard of `ArmNetworks.XML_PATHS` (SP3.1 #1456 Q1, Issue #1459) on the native side: every network
 * [NativeExampleRegistry] registers must be in the list that `EntryProbeSingleTargetTest` (`:core`)
 * walks, so a network registered here first fails until its InOuts are checked for a single entry
 * target. The native registry runs a subset of the JVM networks; the `:desktop-ui` guard pins the
 * list's equality with `ExampleRegistry`.
 */
class ArmNetworksCoverNativeExampleRegistryTest {
	@Test
	fun `every network the native registry registers is an arm network`() {
		val armXml = ArmNetworks.XML_PATHS.map { Resources.read(it) }.toSet()

		for (name in NativeExampleRegistry.AVAILABLE) {
			assertTrue(
				NativeExampleRegistry.networkXmlOf(name) in armXml,
				"the network of native example '$name' is not in ArmNetworks.XML_PATHS"
			)
		}
	}
}
