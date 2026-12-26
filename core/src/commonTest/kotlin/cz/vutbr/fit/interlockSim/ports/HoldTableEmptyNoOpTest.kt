/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import kotlin.test.Test

/**
 * ADR part 2 §2.5, "What the hold may not add": with an empty hold table the evaluation at the control step is a
 * no-op, so the #895 bracket stays byte-equal. The port reads nothing and writes nothing while no train is
 * held; a whole run with and without the evaluation is compared in `HoldTableEmptyByteEqualTest`.
 *
 * The same table answers clause (c) of `ShuntingLoop.hasActionableWork` (ADR part 1b O4): a held train with no
 * route ahead is actionable work, a held train with its route set is not.
 */
class HoldTableEmptyNoOpTest {
	private val world = FakeHoldWorld(time = 10.0)
	private val port = DefaultTrainLifecyclePort(world, { DispatchLoopSnapshot.EMPTY }, { RouteTable.EMPTY })

	@Test
	fun `an empty hold table reads and writes nothing at the control step`() {
		repeat(100) { port.evaluateHolds() }

		assertThat(world.reads, name = "world reads").isEqualTo(0)
		assertThat(world.aspectWrites).isEmpty()
		assertThat(port.hasHeldTrainWithoutRoute()).isFalse()
		assertThat(world.reads, name = "world reads after the actionable-work query").isEqualTo(0)
	}

	@Test
	fun `a held train with no route ahead counts as actionable work`() {
		world.active += "T1"
		world.signalAhead["T1"] = "S1"
		world.aspects["S1"] = Signal.FREE
		port.hold("T1", HoldRelease.OnRelease)

		assertThat(port.hasHeldTrainWithoutRoute()).isTrue()
	}

	@Test
	fun `a held train whose route is set is not actionable work by the hold`() {
		world.active += "T1"
		world.signalAhead["T1"] = "S1"
		world.withRouteAhead += "T1"
		port.hold("T1", HoldRelease.OnRelease)

		assertThat(port.hasHeldTrainWithoutRoute()).isFalse()
	}
}
