/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.CommonTestFixtures
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import cz.vutbr.fit.interlockSim.testutil.ScriptedPlannerScripts
import org.koin.core.component.get
import kotlin.test.Test

/**
 * The R44 pin on [wireSynchronousDispatcher] (Issue #1588, PR 1), on JVM and linuxX64: the rule-based synchronous
 * wiring, which `:fast-sim` and the `*Sync` examples run, keeps the empty route table (it takes none) and sends no
 * V2 command and no hold. A whole `shuntingLoop` run drains only the rule-based kinds (an admission and the
 * key-less, precondition-less route of a `ReservePath`): never a hold, a hold release, an emergency command, a
 * renewal, a release by route id or a route with a route key or a precondition. The source-level half of the pin
 * is `EmptyRouteTableTripwireTest`.
 */
class RuleBasedWiringSendsNoV2CommandTest : CommonKoinTestBase() {
	@Test
	fun theSynchronousWiringDrainsNoV2CommandAndNoHold() {
		val commits = mutableListOf<CommandCommit>()
		val context = CommonTestFixtures.parseSimulationContext(NetworkResources.VYHYBNA_XML, get()).tracked()
		context.getInOuts()
		val loop = ShuntingLoop(context, ScriptedPlannerScripts.SHUNTING_LOOP_END_TIME)
		wireSynchronousDispatcher(context, loop, commitObserver = commits::add)
		context.setMainProcess(loop)
		context.run()

		assertThat(loop.getTrainsExited(), name = "trains exited").isGreaterThan(0)
		assertThat(commits.size, name = "drained commands").isGreaterThan(0)
		assertThat(commits.map { it.command }.filter(::isV2OrHold), name = "V2 or hold commands").isEmpty()
		assertThat(commits.filter { it.isEmergency }, name = "emergency commits").isEmpty()
	}

	private fun isV2OrHold(command: LowLevelCommand): Boolean =
		when (command) {
			is LowLevelCommand.AdmitTrain -> false
			is LowLevelCommand.SetRoute -> command.routeKey != null || command.precondition != null
			else -> true
		}
}
