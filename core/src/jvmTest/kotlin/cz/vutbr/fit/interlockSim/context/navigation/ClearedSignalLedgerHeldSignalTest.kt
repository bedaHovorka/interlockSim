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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.DefaultNetworkActuatorPort
import cz.vutbr.fit.interlockSim.testutil.assertReservationSuccess
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The held-signal check of [ClearedSignalLedger] (Issue #1484 row (a), ruling H1; command-model ADR part 2 §2.5):
 * while a hold is live, its signal shows no proceed aspect again. The marks are per semaphore, every proceed
 * writer asks before it writes, a held signal is left at STOP (the route is still granted, no denial) and the
 * withheld clearing is noted for the end of the hold. STOP writes always pass.
 *
 * On `vyhybna.xml`, main line `A - zA - vA - doA1 - doB1 - vB - zB - B`; `zA`/`doB1` face an `A -> B` movement.
 */
class ClearedSignalLedgerHeldSignalTest : PathReservationServiceTestBase() {
	private val ledger = ClearedSignalLedger()
	private lateinit var configurator: RouteSignalConfigurator
	private lateinit var aToB: List<DynamicTrackBlock>

	@BeforeEach
	fun setUpConfigurator() {
		configurator = RouteSignalConfigurator(environment, ledger)
		aToB =
			listOf(
				blockBetween("A", "zA"),
				blockBetween("zA", "vA"),
				blockBetween("vA", "doA1"),
				blockBetween("doA1", "doB1"),
				blockBetween("doB1", "vB"),
				blockBetween("vB", "zB"),
				blockBetween("zB", "B")
			)
	}

	@Test
	fun `a held semaphore START stays at STOP, is not recorded and the route setting goes on`() {
		val doA1 = findSemaphoreByName("doA1")
		val towardA = blockBetween("vA", "doA1")
		ledger.markHeld(doA1)

		val result = configurator.configureStartSignal("t1", doA1, listOf(towardA), towardA)

		assertThat(result).isEqualTo(StartSignalResult.Configured)
		assertThat(doA1.signal).isEqualTo(Signal.STOP)
		assertThat(ledger.snapshotClearedSemaphores("t1")).isEmpty()
		assertThat(ledger.proceedSuppressedDuringHold(doA1)).isTrue()
	}

	@Test
	fun `a held InOut inSemaphore stays at STOP on a fresh and on an already-owned START`() {
		val inOutA = inOutNamed("A")
		ledger.markHeld(inOutA.inSemaphore)

		configurator.configureStartSignal("t1", inOutA, aToB, aToB.first())
		configurator.configureAlreadyOwnedStartSignal("t1", inOutA, aToB)

		assertThat(inOutA.inSemaphore.signal).isEqualTo(Signal.STOP)
		assertThat(ledger.snapshotClearedSemaphores("t1")).isEmpty()
	}

	@Test
	fun `a held intermediate semaphore stays at STOP while the other boundaries clear`() {
		val zA = findSemaphoreByName("zA")
		ledger.markHeld(zA)

		configurator.configureIntermediateSemaphores("t1", aToB, aToB.toSet())

		assertThat(zA.signal).isEqualTo(Signal.STOP)
		assertThat(ledger.snapshotClearedSemaphores("t1").map { it.name }).containsExactly("doB1")
		assertThat(ledger.proceedSuppressedDuringHold(zA)).isTrue()
	}

	@Test
	fun `a held bypass START and a held already-owned START stay at STOP`() {
		val doA1 = findSemaphoreByName("doA1")
		ledger.markHeld(doA1)

		configurator.configureBypassStartSignal("t1", doA1, listOf(blockBetween("vA", "doA1")))
		configurator.configureAlreadyOwnedStartSignal("t1", doA1, listOf(blockBetween("vA", "doA1")))

		assertThat(doA1.signal).isEqualTo(Signal.STOP)
		assertThat(ledger.snapshotClearedSemaphores("t1")).isEmpty()
	}

	@Test
	fun `unmarking ends the check and forgets the withheld clearing`() {
		val zA = findSemaphoreByName("zA")
		ledger.markHeld(zA)
		configurator.configureIntermediateSemaphores("t1", aToB, aToB.toSet())

		ledger.unmarkHeld(zA)
		configurator.configureIntermediateSemaphores("t1", aToB, aToB.toSet())

		assertThat(ledger.proceedSuppressedDuringHold(zA)).isFalse()
		assertThat(zA.signal.isAllowing()).isTrue()
		assertThat(ledger.isHeld(zA)).isFalse()
	}

	@Test
	fun `a held semaphore is never recorded as cleared`() {
		val zA = findSemaphoreByName("zA").also { it.signal = Signal.S80 }
		ledger.markHeld(zA)

		ledger.recordClearedSemaphore("t1", zA)

		assertThat(ledger.hasClearedSignals("t1")).isFalse()
	}

	@Test
	fun `the actuator refuses a proceed aspect on a held signal and lets STOP through`() {
		val marks = simulationContext.getRoutingServices().getHeldSignalMarks()
		val zA = findSemaphoreByName("zA")
		marks.markHeldSignal(zA)
		val actuator = DefaultNetworkActuatorPort(simulationContext)

		assertThat(actuator.setSignalAspect("zA", Signal.S80, "t1")).isFalse()
		assertThat(actuator.setSignalAspect("zA", Signal.S80)).isFalse()
		assertThat(zA.signal).isEqualTo(Signal.STOP)
		assertThat(actuator.setSignalAspect("zA", Signal.STOP, "t1")).isTrue()

		marks.unmarkHeldSignal(zA)
		assertThat(actuator.setSignalAspect("zA", Signal.S80, "t1")).isTrue()
	}

	@Test
	fun `a route through a held signal is granted with the signal left at STOP`() {
		val marks = simulationContext.getRoutingServices().getHeldSignalMarks()
		val zA = findSemaphoreByName("zA")
		marks.markHeldSignal(zA)

		assertReservationSuccess(service.reservePath("t1", inOutNamed("A"), inOutNamed("B")))

		assertThat(zA.signal).isEqualTo(Signal.STOP)
		assertThat(marks.proceedSuppressedDuringHold(zA)).isTrue()
		assertThat(findSemaphoreByName("doB1").signal.isAllowing()).isTrue()
	}
}
