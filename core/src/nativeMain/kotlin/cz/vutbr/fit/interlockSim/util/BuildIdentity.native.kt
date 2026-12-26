/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.util

import kotlin.experimental.ExperimentalNativeApi

/**
 * The native [BuildIdentity] (Issue #1482, fix round 1): a native binary records no command stream, so its build is
 * [DEVELOPMENT_BUILD]; its platform names the operating system family and the CPU architecture.
 */
@OptIn(ExperimentalNativeApi::class)
actual object BuildIdentity {
	actual val build: String = DEVELOPMENT_BUILD

	actual val platform: String =
		"native/${Platform.osFamily.name.lowercase()}/${Platform.cpuArchitecture.name.lowercase()}"
}
