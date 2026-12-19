/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.BuiltinNetworks

/**
 * The one list of the networks a control arm or an LLM arm runs (SP3.1 #1456 Q1, Issue #1459).
 *
 * `EntryProbeSingleTargetTest` (`:core`) checks every InOut of every network named here. Two guard
 * tests keep the list complete: `ArmNetworksMatchExampleRegistryTest` (`:desktop-ui`) asserts it
 * equals the networks `ExampleRegistry` registers, and `ArmNetworksCoverNativeExampleRegistryTest`
 * (`:fast-sim`) asserts that every network `NativeExampleRegistry` registers is in it. A newly
 * registered network fails a guard until it is added here.
 */
object ArmNetworks {
	/** Classpath locations of the arm networks, in [BuiltinNetworks] order. */
	val XML_PATHS: List<String> =
		listOf(
			BuiltinNetworks.VYHYBNA_XML_PATH,
			BuiltinNetworks.CERVENY_UJEZD_XML_PATH,
			BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH
		)
}
