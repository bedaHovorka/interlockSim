/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1588, PR 1, owner ruling R44): the planner-less arm emits only V1 decision kinds.
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.SimulationContextFactory
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherRunRecorder
import cz.vutbr.fit.interlockSim.dispatcher.planner.RunEndCause
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.createExampleContext
import cz.vutbr.fit.interlockSim.testutil.runWithItsDispatcher
import cz.vutbr.fit.interlockSim.testutil.testModuleFull
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.core.module.Module
import org.koin.test.get
import java.util.concurrent.TimeUnit

/**
 * Issue #1588 (PR 1, owner ruling R44), the decision-level half of the rule-based arms' run-level check: a whole
 * run of the planner-less arm of `ExampleRegistry.wireDispatcherAgent` emits no V2 and no hold decision. The
 * decision kinds of the run (the recorded kinds the run recorder counts in [DispatcherRunSnapshot.emittedByActionType]:
 * a command's `recordedKind()`, so `CancelTrainRoutes` counts as `ReleaseRoute` and `no_op` as `NoAction`) stay
 * inside the V1 set, and no train-waiting command kind leaves
 * the run: no hold, no renewal, no cancel or release by route id, no emergency kind (nothing produces one before
 * #1484) and no tool-driven V2 route (the arm's rule planner produces admissions and hop routes only). There is
 * deliberately no commit-observation seam on this arm (the command capture exists only on the routed LLM path),
 * so this pin closes the R44 chain together with the command-level half — `CommandTranslatorEmptyTableTest`
 * plans nothing table-backed on the empty table the arm reads — and the wiring-level half,
 * `ArmRouteTableWiringTest`, which pins the empty instance itself.
 */
class RuleBasedArmEmitsOnlyV1DecisionKindsTest : KoinTestBase() {
	override fun getTestModule(): Module = testModuleFull

	@ParameterizedTest(name = "{0}")
	@ValueSource(
		strings = [
			"createShuntingLoopExample:${ExampleNames.SHUNTING_LOOP}",
			"createCervenyUjezdExample:${ExampleNames.CERVENY_UJEZD}"
		]
	)
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	fun `a whole run of the rule-based arm emits only V1 decision kinds`(example: String) {
		val (factoryMethod, exampleName) = example.split(":")
		val context: DefaultSimulationContext =
			createExampleContext(get<ExampleRegistry>(), get<SimulationContextFactory>(), factoryMethod, exampleName, "600")
		val loop = context.mainProcess as ShuntingLoop

		// Issue #1585: the lock-stepped console arm needs its dispatcher runtime started around the run.
		context.runWithItsDispatcher()

		assertThat(loop.getTrainsExited(), name = "trains exited").isGreaterThan(0)
		val recorder = checkNotNull(context.scope.getOrNull<DispatcherRunRecorder>()) { "no run recorder" }
		val snapshot = recorder.finish(RunEndCause.NATURAL_COMPLETION)

		assertThat(snapshot.emittedByActionType.keys, name = "decision kinds of the rule-based run")
			.isEqualTo(V1_DECISION_KINDS)
	}

	private companion object {
		/**
		 * The measured V1 kinds of a whole rule-based arm run (both networks below emit exactly these): the
		 * admission and the hop reservation decisions of the rule planner. An exact pin, so a new decision kind —
		 * in particular any V2 or hold kind the planner should never have — fails this test loudly.
		 */
		val V1_DECISION_KINDS = setOf("ReservePath", "ApproveTrain")
	}
}
