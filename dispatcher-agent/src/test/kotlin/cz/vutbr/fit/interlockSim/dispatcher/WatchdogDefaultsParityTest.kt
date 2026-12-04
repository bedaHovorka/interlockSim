/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.watchdog.WatchdogSettings
import cz.vutbr.fit.interlockSim.sim.IdleWorkWatchdog
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * The run watchdog's defaults have two homes (Issue #1485, ruling R4): `DispatcherRunConfig` (system property,
 * committed properties resource, code constant) for the JVM, and `:core` `WatchdogSettings.DEFAULT` for
 * `:fast-sim`, which must not depend on `:dispatcher-agent`. This test keeps them equal, on every tier.
 */
@DisplayName("Watchdog defaults: DispatcherRunConfig equals the :core fallbacks (Issue #1485)")
class WatchdogDefaultsParityTest {
	@Test
	@DisplayName("the code constants equal WatchdogSettings.DEFAULT")
	fun codeConstantsMatchCore() {
		assertThat(DispatcherRunConfig().watchdogSettings()).isEqualTo(WatchdogSettings.DEFAULT)
		assertThat(DispatcherRunConfig().idleBoundSimSeconds).isEqualTo(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)
	}

	@Test
	@DisplayName("the committed properties resource equals WatchdogSettings.DEFAULT")
	fun committedResourceMatchesCore() {
		val shipped = DispatcherRunConfig.fromProperties(properties = { null })

		assertThat(shipped.watchdogSettings()).isEqualTo(WatchdogSettings.DEFAULT)
		assertThat(shipped.idleBoundSimSeconds).isEqualTo(IdleWorkWatchdog.DEFAULT_BOUND_SIM_SECONDS)
	}
}
