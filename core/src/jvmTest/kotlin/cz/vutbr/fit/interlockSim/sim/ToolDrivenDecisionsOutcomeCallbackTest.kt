/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Simulation Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.stream.Stream

/**
 * Issue #960: [applyToolDrivenToActuator] reports what the actuator answered through its
 * `onOutcome` callback, so the asynchronous applier can build its observation outcome from the
 * shared helper instead of inlining a copy of it. The ReleaseRoute and RequestRoute callback cases
 * live in [ToolDrivenDecisionsReleaseRouteTest] and [ToolDrivenDecisionsRequestRouteTest].
 */
@DisplayName("applyToolDrivenToActuator reports its outcome through onOutcome (Issue #960)")
class ToolDrivenDecisionsOutcomeCallbackTest {
	private fun applyCollecting(
		decision: DispatchDecision,
		actuator: NetworkActuatorPort
	): List<ToolDrivenOutcome> {
		val outcomes = mutableListOf<ToolDrivenOutcome>()
		decision.applyToolDrivenToActuator(actuator, "unit-test") { outcomes += it }
		return outcomes
	}

	@ParameterizedTest(name = "applied={0}")
	@ValueSource(booleans = [true, false])
	fun `SetSignalAspect reports SignalSet exactly once`(applied: Boolean) {
		val actuator =
			mockk<NetworkActuatorPort>().also {
				every { it.setSignalAspect("zA", Signal.FREE, "T-1") } returns applied
			}

		val outcomes = applyCollecting(DispatchDecision.SetSignalAspect("zA", Signal.FREE, "T-1"), actuator)

		assertThat(outcomes).isEqualTo(listOf<ToolDrivenOutcome>(ToolDrivenOutcome.SignalSet(applied)))
		verify(exactly = 1) { actuator.setSignalAspect("zA", Signal.FREE, "T-1") }
	}

	@ParameterizedTest(name = "applied={0}")
	@ValueSource(booleans = [true, false])
	fun `SetSwitchPosition reports SwitchSet exactly once`(applied: Boolean) {
		val actuator =
			mockk<NetworkActuatorPort>().also {
				every { it.setSwitchPosition("v1", RailSwitch.Conf.BRANCH) } returns applied
			}

		val outcomes = applyCollecting(DispatchDecision.SetSwitchPosition("v1", RailSwitch.Conf.BRANCH), actuator)

		assertThat(outcomes).isEqualTo(listOf<ToolDrivenOutcome>(ToolDrivenOutcome.SwitchSet(applied)))
		verify(exactly = 1) { actuator.setSwitchPosition("v1", RailSwitch.Conf.BRANCH) }
	}

	@Test
	fun `the default no-op callback still applies the decision`() {
		val actuator =
			mockk<NetworkActuatorPort>().also { every { it.setSwitchPosition("v1", RailSwitch.Conf.MAIN) } returns true }

		DispatchDecision.SetSwitchPosition("v1", RailSwitch.Conf.MAIN).applyToolDrivenToActuator(actuator, "unit-test")

		verify(exactly = 1) { actuator.setSwitchPosition("v1", RailSwitch.Conf.MAIN) }
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("nonToolDecisions")
	fun `a non-tool decision is a programming error and reports nothing`(decision: DispatchDecision) {
		val outcomes = mutableListOf<ToolDrivenOutcome>()

		assertFailure {
			decision.applyToolDrivenToActuator(mockk(), "unit-test") { outcomes += it }
		}.isInstanceOf(IllegalStateException::class)
		assertThat(outcomes).isEmpty()
	}

	/**
	 * Issue #1483: the hold row of [nonToolDecisions] was the retired HoldTrain decision. A hold is now the
	 * low-level `Hold` on `TrainLifecyclePort`, so no path through this helper is left: the decision subtypes are
	 * exactly the four tool-driven ones and the three non-tool rows above, and no tool-driven outcome is a hold.
	 */
	@Test
	fun `no hold decision or hold outcome reaches this helper`() {
		val toolDriven = setOf("SetSignalAspect", "SetSwitchPosition", "ReleaseRoute", "RequestRoute")
		val nonTool = nonToolDecisions().toList().map { (it.get().single() as DispatchDecision)::class.simpleName }.toSet()

		val decisionSubtypes = DispatchDecision::class.sealedSubclasses.map { it.simpleName }.toSet()

		assertThat(decisionSubtypes).isEqualTo(toolDriven + nonTool)
		assertThat(nonTool).isEqualTo(setOf("NoAction", "ApproveTrain", "ReservePath"))
		assertThat(ToolDrivenOutcome::class.sealedSubclasses.mapNotNull { it.simpleName }.filter { "Hold" in it })
			.isEmpty()
	}

	companion object {
		@JvmStatic
		fun nonToolDecisions(): Stream<Arguments> =
			Stream.of(
				Arguments.of(DispatchDecision.NoAction),
				Arguments.of(DispatchDecision.ApproveTrain("T-1")),
				// Issue #1483: the fourth row was the decision HoldTrain, now retired; the absence of any hold
				// path through this helper is asserted by `no hold decision or hold outcome reaches this helper`.
				Arguments.of(DispatchDecision.ReservePath("T-1", "zA", "doB1"))
			)
	}
}
