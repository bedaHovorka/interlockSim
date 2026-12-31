/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator — Dispatcher Agent Tests
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isSameInstanceAs
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.context.SimulationController
import cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherPlanner
import cz.vutbr.fit.interlockSim.dispatcher.testutil.CONTROL_STEP
import cz.vutbr.fit.interlockSim.dispatcher.testutil.SelfPacedSimClock
import cz.vutbr.fit.interlockSim.dispatcher.testutil.SleepingPacingRecorder
import cz.vutbr.fit.interlockSim.dispatcher.testutil.SpeedDroppingPacingRecorder
import cz.vutbr.fit.interlockSim.dispatcher.testutil.SpeedDroppingSimClock
import cz.vutbr.fit.interlockSim.dispatcher.testutil.runProcessedCycles
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DefaultDispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.emptySnapshot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * Unit tests for [AgentLoopDriver].
 *
 * Verifies:
 * - Correct cycle order: sense → decide → post → [SimulationController.awaitIfPaused]; the driver thread
 *   never calls [SimulationController.throttle] (Issue #1618: only the simulation thread applies a rate)
 * - Decisions returned by [DispatcherPlanner.plan] are posted to the hand-off ([DirectDecisionHandOff])
 * - Decisions are **posted** (not applied in-process) — the driver thread never
 *   mutates simulation state
 * - [SimulationController] is only used in the driver; it is not accessible to the
 *   planner or observation
 *
 * Uses a hand-written [RecordingSimulationController] to capture call order and
 * mockk for [NetworkPerceptionPort] and [DispatcherPlanner].
 *
 * @since Issue #732 (SP0.10 — Goal 10)
 */
@DisplayName("AgentLoopDriver — paced sense-decide-act cycle")
@Timeout(10, unit = TimeUnit.SECONDS)
class AgentLoopDriverTest {
	private lateinit var perceptionPort: NetworkPerceptionPort
	private lateinit var planner: DispatcherPlanner
	private lateinit var commandQueue: DirectDecisionHandOff
	private lateinit var controller: RecordingSimulationController

	@BeforeEach
	fun setUp() {
		perceptionPort = mockk(relaxed = true)
		planner = mockk(relaxed = true)
		commandQueue = DirectDecisionHandOff()
		controller = RecordingSimulationController()

		// Default: snapshot at simTime=0.0; planner returns NoAction
		every { perceptionPort.snapshot() } returns emptySnapshot(0.0)
		coEvery { planner.plan(any()) } returns listOf(HighLevelCommand.NoOp())
	}

	private fun makeDriver(): AgentLoopDriver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller)

	// ── Cycle order ─────────────────────────────────────────────────────────

	@Nested
	@DisplayName("Cycle order contract")
	inner class CycleOrder {
		/**
		 * The canonical invariant from SP0.10 (#732):
		 * sense → decide → post → awaitIfPaused; since Issue #1618 no throttle follows on this thread.
		 *
		 * Verified by recording when each collaborator is invoked.
		 */
		@Test
		@DisplayName("sense → decide → post → awaitIfPaused, and no throttle on the driver thread (Issue #1618)")
		fun cycleOrderIsCorrect() {
			val callOrder = mutableListOf<String>()

			every { perceptionPort.snapshot() } answers {
				callOrder += "sense"
				emptySnapshot(1.0)
			}

			val dispatchObsSlot = slot<DispatchObservation>()
			coEvery { planner.plan(capture(dispatchObsSlot)) } answers {
				// Sense must have happened before decide
				assertThat(callOrder.last()).isEqualTo("sense")
				callOrder += "decide"
				listOf(HighLevelCommand.ApproveTrain("T1"))
			}

			val controllerWithOrder =
				object : SimulationController {
					var awaitCalledAfterPost = false

					override suspend fun awaitIfPaused() {
						// Post must have happened before awaitIfPaused
						assertThat(commandQueue.approximateSize()).isEqualTo(1)
						awaitCalledAfterPost = true
						callOrder += "awaitIfPaused"
					}

					override fun throttle(simDeltaSeconds: Double) {
						callOrder += "throttle"
					}

					override fun isPaused(): Boolean = false

					override fun pollStepEvent(): Boolean = false

					override fun pollStepTime(): Double? = null

					override fun requestPause() = Unit

					override fun requestResume() = Unit

					override fun currentSpeedMultiplier(): Double = 1.0
				}

			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controllerWithOrder)

			runBlocking { driver.runCycle() }

			assertThat(callOrder).containsExactly("sense", "decide", "awaitIfPaused")
			assertThat(controllerWithOrder.awaitCalledAfterPost).isTrue()
		}

		@Test
		@DisplayName("PACE honours the pause and reads no speed: the driver thread applies no rate (Issue #1618)")
		fun paceHonoursPauseAndAppliesNoRate() {
			val callOrder = mutableListOf<String>()
			val orderedController =
				object : SimulationController {
					override suspend fun awaitIfPaused() {
						callOrder += "awaitIfPaused"
					}

					override fun throttle(simDeltaSeconds: Double) {
						callOrder += "throttle"
					}

					override fun isPaused(): Boolean = false

					override fun pollStepEvent(): Boolean = false

					override fun pollStepTime(): Double? = null

					override fun requestPause() = Unit

					override fun requestResume() = Unit

					override fun currentSpeedMultiplier(): Double {
						callOrder += "currentSpeedMultiplier"
						return 1.0
					}
				}

			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, orderedController)

			runBlocking { driver.runCycle() }

			assertThat(callOrder).containsExactly("awaitIfPaused")
		}
	}

	// ── Decisions posted, not applied ─────────────────────────────────────────

	@Nested
	@DisplayName("Decisions posted to queue, not applied in-process")
	inner class DecisionsPosted {
		@Test
		@DisplayName("decisions returned by dispatcher are posted to commandQueue")
		fun decisionsArePosted() {
			val expected =
				listOf(
					HighLevelCommand.ApproveTrain("T1"),
					HighLevelCommand.ReservePath("T1", "zA", "doA1")
				)
			coEvery { planner.plan(any()) } returns expected

			runBlocking { makeDriver().runCycle() }

			val posted = commandQueue.drain()
			assertThat(posted).containsExactly(*expected.toTypedArray())
		}

		@Test
		@DisplayName("driver does not apply decisions itself — queue holds them until drained")
		fun driverDoesNotApplyDecisions() {
			coEvery { planner.plan(any()) } returns listOf(HighLevelCommand.ApproveTrain("T1"))

			// No actuator ports or approval callbacks are involved — this driver only posts.
			// Verify that the queue grows after runCycle and that the driver returned normally.
			runBlocking { makeDriver().runCycle() }

			// The decision is still in the queue (no applier draining it in this test)
			assertThat(commandQueue.approximateSize()).isEqualTo(1)
		}

		@Test
		@DisplayName("NoAction is posted to queue (dispatcher always returns at least NoAction)")
		fun noActionIsPosted() {
			coEvery { planner.plan(any()) } returns listOf(HighLevelCommand.NoOp())

			runBlocking { makeDriver().runCycle() }

			val posted = commandQueue.drain()
			assertThat(posted).containsExactly(HighLevelCommand.NoOp())
		}

		@Test
		@DisplayName("empty decision list results in nothing posted")
		fun emptyDecisionListPostsNothing() {
			// Planner may return an empty list (though RuleBasedDispatcher returns at least NoAction)
			coEvery { planner.plan(any()) } returns emptyList()

			runBlocking { makeDriver().runCycle() }

			assertThat(commandQueue.drain()).isEmpty()
		}
	}

	// ── Stale-tick guard ───────────────────────────────────────────────────────

	@Nested
	@DisplayName("Stale-tick guard (polling mode)")
	inner class StaleTick {
		@Test
		@DisplayName("stagnant simTime: cycle is skipped — no re-decide, pause still honoured (SP0.11)")
		fun stagnantSimTimeSkipsCycle() {
			// SP0.11: a snapshot whose simTime equals the previous cycle's is a re-read of the
			// same sim tick. runCycle returns early — the dispatcher must NOT re-decide on
			// identical state (duplicate-ReservePath source, Issue #742 investigation) and
			// only awaitIfPaused still runs so pause is honoured.
			every { perceptionPort.snapshot() } returns emptySnapshot(10.0)

			val driver = makeDriver()
			runBlocking {
				driver.runCycle() // prevSimTime = 0 → processed
				driver.runCycle() // snapshot still 10.0 → skipped (early return)
			}

			assertThat(controller.throttleCalls).isEqualTo(0)
			assertThat(controller.awaitCalls).isEqualTo(2)
			coVerify(exactly = 1) { planner.plan(any()) }
		}
	}

	// ── Dispatcher receives correct observation ────────────────────────────────

	@Nested
	@DisplayName("Dispatcher receives observation built from snapshot")
	inner class ObservationContent {
		@Test
		@DisplayName("observation snapshot matches the sensed snapshot")
		fun observationSnapshotMatchesSensed() {
			val expectedSnapshot = emptySnapshot(42.0)
			every { perceptionPort.snapshot() } returns expectedSnapshot

			val capturedObs = slot<DispatchObservation>()
			coEvery { planner.plan(capture(capturedObs)) } returns listOf(HighLevelCommand.NoOp())

			runBlocking { makeDriver().runCycle() }

			assertThat(capturedObs.captured.snapshot).isEqualTo(expectedSnapshot)
		}

		@Test
		@DisplayName("dispatcher is called exactly once per runCycle call")
		fun dispatcherCalledOncePerCycle() {
			runBlocking { makeDriver().runCycle() }

			coVerify(exactly = 1) { planner.plan(any()) }
		}

		@Test
		@DisplayName("perception port is called exactly once per runCycle call")
		fun perceptionPortCalledOncePerCycle() {
			runBlocking { makeDriver().runCycle() }

			verify(exactly = 1) { perceptionPort.snapshot() }
		}
	}

	// ── Sensor-port atomicity (tearing fix) ───────────────────────────────────

	@Nested
	@DisplayName("dispatchLoopSensorPort is read atomically, once per cycle")
	inner class ObservationProviderAtomicity {
		/**
		 * Regression test for the tearing bug: [AgentLoopDriver] used to call three
		 * separate providers (unapproved trains, inner/outer block inputs), each of
		 * which could observe a different sim tick if the sim thread republished
		 * [ShuntingLoop.TickObservation] in between. Now there is a single
		 * [cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort.snapshot] call per
		 * cycle (SP4.2, Issue #564), so this asserts it is invoked exactly once and
		 * that all three [DispatchObservation] fields come from that single
		 * returned bundle.
		 */
		@Test
		@DisplayName("sensor port snapshot is taken exactly once per runCycle call")
		fun observationProviderCalledOncePerCycle() {
			var callCount = 0
			val sensorPort =
				DefaultDispatchLoopSensorPort {
					callCount++
					// A publishable record (non-EMPTY snapshot), like its sibling test — a record
					// whose snapshot is the EMPTY sentinel would short-circuit before DECIDE and
					// silently re-pin this test to the short-circuit path instead of a full cycle.
					ShuntingLoop.TickObservation(emptyList(), emptyList(), emptyList(), tick = 1L, snapshot = emptySnapshot(0.0))
				}
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, sensorPort)

			runBlocking { driver.runCycle() }

			assertThat(callCount).isEqualTo(1)
		}

		@Test
		@DisplayName("all three DispatchObservation fields come from the same TickObservation instance")
		fun allThreeFieldsComeFromSameTick() {
			val tickA =
				ShuntingLoop.TickObservation(
					queuedTrains = listOf(QueuedTrainObservation("T1", "OUT1", "IN1")),
					innerBlockInputs =
						listOf(
							BlockInputObservation(
								blockId = "innerA",
								towardSemaphoreName = "semA",
								state = TrackFacility.State.FREE,
								ownerTrainId = null,
								isApproachingThisInput = false,
								pathSetUpTowardThisInput = false,
								pathAlreadyExtendedBeyond = false
							)
						),
					outerBlockInputs =
						listOf(
							BlockInputObservation(
								blockId = "outerA",
								towardSemaphoreName = "semB",
								state = TrackFacility.State.FREE,
								ownerTrainId = null,
								isApproachingThisInput = false,
								pathSetUpTowardThisInput = false,
								pathAlreadyExtendedBeyond = false
							)
						),
					tick = 1L,
					snapshot = emptySnapshot(0.0)
				)
			// A second, distinguishable tick — if the driver ever split its reads across two
			// provider calls, some fields would come from tickB instead of tickA.
			val tickB =
				ShuntingLoop.TickObservation(
					queuedTrains = listOf(QueuedTrainObservation("T2", "OUT2", "IN2")),
					innerBlockInputs = emptyList(),
					outerBlockInputs = emptyList()
				)
			var callCount = 0
			val sensorPort =
				DefaultDispatchLoopSensorPort {
					callCount++
					if (callCount == 1) tickA else tickB
				}
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, sensorPort)

			val capturedObs = slot<DispatchObservation>()
			coEvery { planner.plan(capture(capturedObs)) } returns listOf(HighLevelCommand.NoOp())

			runBlocking { driver.runCycle() }

			assertThat(capturedObs.captured.unapprovedTrains).isSameInstanceAs(tickA.queuedTrains)
			assertThat(capturedObs.captured.innerBlockInputs).isSameInstanceAs(tickA.innerBlockInputs)
			assertThat(capturedObs.captured.outerBlockInputs).isSameInstanceAs(tickA.outerBlockInputs)
		}

		/**
		 * Issue #1354: the snapshot and the queue come from one tick-stamped record. The perception
		 * port already holds a newer snapshot (tick 6) than the record (tick 5) — the torn state a
		 * second read could pair with tick 5's queue. The planner must get tick 5's snapshot with
		 * tick 5's queue, and the perception port must not be touched at all.
		 */
		@Test
		@DisplayName("the planner gets the snapshot and the queue of one tick-stamped record")
		fun snapshotAndQueueComeFromOneRecord() {
			val snapshot5 = emptySnapshot(10.0)
			val queue5 = listOf(QueuedTrainObservation("T5", "OUT5", "IN5"))
			val record5 =
				ShuntingLoop.TickObservation(
					queuedTrains = queue5,
					innerBlockInputs = emptyList(),
					outerBlockInputs = emptyList(),
					tick = 5L,
					snapshot = snapshot5
				)
			val strictPerceptionPort = mockk<NetworkPerceptionPort>()
			every { strictPerceptionPort.snapshot() } returns emptySnapshot(12.0)
			val driver =
				AgentLoopDriver(
					strictPerceptionPort,
					planner,
					commandQueue,
					controller,
					DefaultDispatchLoopSensorPort { record5 }
				)
			val capturedObs = slot<DispatchObservation>()
			coEvery { planner.plan(capture(capturedObs)) } returns listOf(HighLevelCommand.NoOp())

			runBlocking { driver.runCycle() }

			assertThat(capturedObs.captured.snapshot).isSameInstanceAs(snapshot5)
			assertThat(capturedObs.captured.unapprovedTrains).isSameInstanceAs(queue5)
			confirmVerified(strictPerceptionPort)
		}

		/**
		 * Issue #1354, perception-only wiring: a driver built without an explicit sensor port
		 * senses the default port, whose provider pairs an empty dispatch bundle with
		 * [perceptionPort]'s published snapshot — the planner still gets the perception state of
		 * a run with no dispatch loop, and the port is read through the record, not alongside it.
		 */
		@Test
		@DisplayName("the default sensor port pairs the perception snapshot with empty dispatch inputs")
		fun defaultSensorPortPairsPerceptionSnapshotWithEmptyInputs() {
			val wired = emptySnapshot(3.0)
			every { perceptionPort.snapshot() } returns wired
			val driver = makeDriver()
			val capturedObs = slot<DispatchObservation>()
			coEvery { planner.plan(capture(capturedObs)) } returns listOf(HighLevelCommand.NoOp())

			val ran = runBlocking { driver.runCycle() }

			assertThat(ran).isTrue()
			assertThat(capturedObs.captured.snapshot).isSameInstanceAs(wired)
			assertThat(capturedObs.captured.unapprovedTrains).isEmpty()
			assertThat(capturedObs.captured.innerBlockInputs).isEmpty()
			assertThat(capturedObs.captured.outerBlockInputs).isEmpty()
			verify(exactly = 1) { perceptionPort.snapshot() }
			confirmVerified(perceptionPort)
		}

		/** The EMPTY short-circuit is decided by the record's snapshot field, not a second read. */
		@Test
		@DisplayName("the default sensor port's EMPTY snapshot still short-circuits the cycle")
		fun defaultSensorPortEmptySnapshotShortCircuits() {
			every { perceptionPort.snapshot() } returns SimulationSnapshot.EMPTY
			val driver = makeDriver()

			val ran = runBlocking { driver.runCycle() }

			assertThat(ran).isFalse()
			coVerify(exactly = 0) { planner.plan(any()) }
			verify(exactly = 1) { perceptionPort.snapshot() }
			confirmVerified(perceptionPort)
		}
	}

	// ── Controller pacing ──────────────────────────────────────────────────────

	@Nested
	@DisplayName("Controller pacing calls")
	inner class ControllerPacing {
		@Test
		@DisplayName("awaitIfPaused is called once per cycle")
		fun awaitIfPausedCalledOncePerCycle() {
			runBlocking { makeDriver().runCycle() }

			assertThat(controller.awaitCalls).isEqualTo(1)
		}

		@Test
		@DisplayName("throttle is never called on the driver thread (Issue #1618)")
		fun throttleNeverCalledOnTheDriverThread() {
			runBlocking { makeDriver().runCycle() }

			assertThat(controller.throttleCalls).isEqualTo(0)
		}

		@Test
		@DisplayName("multiple cycles each call awaitIfPaused once and throttle never")
		fun multiCycleCallsEachCallControllerOnce() {
			// SP0.11: simTime must advance between cycles, otherwise runCycle treats the
			// snapshot as a stale re-read and skips PACE (see stagnantSimTimeSkipsCycle).
			every { perceptionPort.snapshot() } returnsMany
				listOf(emptySnapshot(1.0), emptySnapshot(2.0), emptySnapshot(3.0))

			val driver = makeDriver()
			val cycleCount = 3

			runBlocking {
				repeat(cycleCount) { driver.runCycle() }
			}

			assertThat(controller.awaitCalls).isEqualTo(cycleCount)
			assertThat(controller.throttleCalls).isEqualTo(0)
		}
	}

	// ── The #926 residual budget, converted (Issue #1618) ─────────────────────────

	@Nested
	@DisplayName("A long plan() leaves no residual budget on the driver thread (Issue #926, converted by #1618)")
	inner class PlannerWallTimeNoDriverThrottle {
		/**
		 * The #926 shape: `planner.plan()` blocks on inference. Before Issue #1618 the driver throttled the simulated
		 * delta minus the wall time spent inside `plan()` (the residual budget). The traffic-simulation-expert ruling
		 * of 2026-12-12 moves every rate to the simulation thread (the R10 pacing controller): after a long `plan()`
		 * the driver throttles nothing and does not read the speed it would have priced the wall time at.
		 */
		@Test
		@DisplayName("a long plan() is followed by no throttle and no speed read")
		fun longPlanLeavesNoDriverThrottle() {
			controller.speedMultiplier = 2.0
			every { perceptionPort.snapshot() } returns emptySnapshot(10.0)
			coEvery { planner.plan(any()) } coAnswers {
				delay(100L)
				listOf(HighLevelCommand.NoOp())
			}

			val processed = runBlocking { makeDriver().runCycle() }

			assertThat(processed).isTrue()
			assertThat(controller.throttleCalls).isEqualTo(0)
			assertThat(controller.speedReads).isEqualTo(0)
			assertThat(controller.awaitCalls).isEqualTo(1)
		}
	}

	// ── Pacing after one long cycle (Issue #1340) ────────────────────────────────

	@Nested
	@DisplayName("Pacing recovers within one cycle after one long plan() (Issue #1340)")
	inner class PacingAfterLongCycle {
		/**
		 * The #1301 campaign shape: the sim thread paces itself on the same controller, so it keeps
		 * running while one `plan()` call is stuck (a 30 s LLM timeout at speed 2 = about 60 sim s).
		 * The next snapshot is then about 60 sim s ahead, but that sim time has already passed on the
		 * wall clock, so PACE must not sleep for it again. Before the fix it did: it subtracted only
		 * the wall time spent inside `plan()`, slept the rest, the sim ran on meanwhile, and every
		 * later cycle saw the same 60 sim s gap — the period ratcheted to the longest `plan()` for
		 * the rest of the run (Červený Újezd run r02: dispatcher actions exactly 58 sim s apart).
		 *
		 * Since Issue #1618 the driver thread applies no rate at all, so the pin is stronger: no throttle
		 * argument (the #1340 bound was at most one control step per cycle; the pre-#1340 code gave about 60).
		 * Speed 20 instead of the production 2.0 keeps the test short (a 60 sim s gap is 3 s of wall
		 * clock, not 30 s). The sim-time period between cycles includes real wall time, so it is
		 * only printed, never asserted (the [cz.vutbr.fit.interlockSim.dispatcher.planner.OllamaTimeoutAbortTest]
		 * ruling: counts, never wall clock).
		 */
		@Test
		@Timeout(value = 60, unit = TimeUnit.SECONDS)
		@DisplayName("no driver-thread throttle re-sleeps sim time that already passed during a long plan()")
		fun throttleDoesNotResleepElapsedSimTime() {
			val clock = SelfPacedSimClock(speedMultiplier = PACE_TEST_SPEED, controlStepSeconds = CONTROL_STEP)
			val pacing = SleepingPacingRecorder(PACE_TEST_SPEED)

			pacedRunOfCyclesAfterOneLongPlan("driver pacing", { clock.simTime() }, pacing, pacing.throttleDeltas)
		}

		/**
		 * The other side of the #1340 fix, converted by Issue #1618: a sim that ran 10 sim s ahead between two
		 * instant cycles is no longer slept for on the driver thread. The simulation thread's pacing controller is the
		 * only rate; the driver waits for the next snapshot signal instead.
		 */
		@Test
		@DisplayName("sim time ahead of the wall clock is not throttled on the driver thread either")
		fun simTimeAheadOfWallClockIsNotThrottledOnTheDriverThread() {
			controller.speedMultiplier = 0.1
			every { perceptionPort.snapshot() } returnsMany listOf(emptySnapshot(2.0), emptySnapshot(12.0))
			val driver = makeDriver()

			runBlocking {
				driver.runCycle()
				driver.runCycle()
			}

			assertThat(controller.throttleCalls).isEqualTo(0)
		}

		/**
		 * The operator-side half of the same shape: the speed decrease lands while a long inference is
		 * blocking the driver, so PACE afterwards sees a fresh, slower multiplier for an interval the
		 * sim matched mostly at the old, fast rate. Pricing that whole interval at the new, slower rate
		 * made `throttle()` ask for minutes of sleep again (2.0 → 0.1 after one 60 sim s cycle leaves
		 * about 57 sim s to be slept at the new speed: about 570 s of wall clock). PACE therefore
		 * prices every interval at the faster of its two endpoint speed multipliers — the previous
		 * PACE's and the controller's current one — so the shift interval is priced at the rate it
		 * actually mostly ran at.
		 *
		 * The pins are the same sim-time bounds as [throttleDoesNotResleepElapsedSimTime]: every
		 * throttle argument beyond the long cycle stays within one control step, as does their sum
		 * (the pre-fix code gives about 60 for cycle 2 — that is this test's RED). Cycle periods are
		 * printed, never asserted, per the
		 * [cz.vutbr.fit.interlockSim.dispatcher.planner.OllamaTimeoutAbortTest] ruling (counts and
		 * sim-time bounds, never wall clock). The recorder never sleeps — a sleeping one would stall
		 * this run inside exactly the minutes-long sleep the defect describes — and the sim clock
		 * ([SpeedDroppingSimClock]) drops its speed with the controller, because the sim thread paces
		 * itself on the same shared controller the operator's speed change reaches; it advances
		 * continuously rather than in whole control steps, since the instant test plans give the
		 * dropped speed no wall time to fill a whole control step with (a production inference costs
		 * tens of seconds per cycle) and the pricing under test does not depend on the floor.
		 */
		@Test
		@Timeout(value = 60, unit = TimeUnit.SECONDS)
		@DisplayName("a speed drop after a long plan() makes the driver thread throttle nothing either")
		fun speedDropAfterLongCycleNeverRepricesTheInterval() {
			val droppedSpeed = 0.1
			val clock = SpeedDroppingSimClock(PACE_TEST_SPEED, droppedSpeed)
			val pacing = SpeedDroppingPacingRecorder(PACE_TEST_SPEED, droppedSpeed) { clock.drop() }

			pacedRunOfCyclesAfterOneLongPlan("speed drop", { clock.simTime() }, pacing, pacing.throttleDeltas) {
				assertThat(pacing.speedDropped, "operator speed drop landed during the run").isTrue()
			}
		}
	}

	// ── Signal-based pacing (SP0.11c, Issue #746) ────────────────────────────────

	@Nested
	@DisplayName("Signal-based pacing (snapshotSignal non-null)")
	inner class SignalBasedPacing {
		/** [runCycle] must not read anything before the signal returns. */
		@Test
		@DisplayName("runCycle awaits the signal before sensing")
		fun runCycleAwaitsSignalBeforeSensing() {
			val callOrder = mutableListOf<String>()
			val signal =
				mockk<SnapshotSignal> {
					every { await() } answers {
						callOrder += "await"
						true
					}
				}
			every { perceptionPort.snapshot() } answers {
				callOrder += "sense"
				emptySnapshot(1.0)
			}
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)

			runBlocking { driver.runCycle() }

			assertThat(callOrder).containsExactly("await", "sense")
		}

		@Test
		@DisplayName("runCycle returns true and posts decisions when the signal is delivered")
		fun runCycleProcessesNormallyWhenSignalled() {
			val signal = mockk<SnapshotSignal> { every { await() } returns true }
			coEvery { planner.plan(any()) } returns listOf(HighLevelCommand.ApproveTrain("T1"))
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)

			val processed = runBlocking { driver.runCycle() }

			assertThat(processed).isTrue()
			assertThat(commandQueue.drain()).containsExactly(HighLevelCommand.ApproveTrain("T1"))
			coVerify(exactly = 1) { planner.plan(any()) }
		}

		/**
		 * The stale-tick guard ([stagnantSimTimeSkipsCycle]'s polling-mode contract) does
		 * not apply once a real [SnapshotSignal] is delivering a fresh snapshot per call —
		 * see [AgentLoopDriver]'s KDoc for why keeping that guard in signal mode is the
		 * exact SP0.11c root cause, not just redundant.
		 */
		@Test
		@DisplayName("unchanged simTime still decides again when re-signalled (guard bypassed)")
		fun unchangedSimTimeStillDecidesWhenSignalled() {
			val signal = mockk<SnapshotSignal> { every { await() } returns true }
			every { perceptionPort.snapshot() } returns emptySnapshot(10.0)
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)

			val results =
				runBlocking {
					listOf(driver.runCycle(), driver.runCycle())
				}

			assertThat(results).containsExactly(true, true)
			coVerify(exactly = 2) { planner.plan(any()) }
			assertThat(controller.throttleCalls).isEqualTo(0)
		}

		@Test
		@DisplayName("runCycle returns false and does not sense/decide when the signal times out")
		fun runCycleShortCircuitsOnSignalTimeout() {
			val signal = mockk<SnapshotSignal> { every { await() } returns false }
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)

			val processed = runBlocking { driver.runCycle() }

			assertThat(processed).isFalse()
			verify(exactly = 0) { perceptionPort.snapshot() }
			coVerify(exactly = 0) { planner.plan(any()) }
			assertThat(commandQueue.drain()).isEmpty()
		}

		@Test
		@DisplayName("a signal timeout does not wait for the pause, so the driver sees a stop in Pause (#1954)")
		fun signalTimeoutDoesNotWaitForThePause() {
			val signal = mockk<SnapshotSignal> { every { await() } returns false }
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)

			runBlocking { driver.runCycle() }

			assertThat(controller.awaitCalls).isEqualTo(0)
			assertThat(controller.throttleCalls).isEqualTo(0)
		}

		@Test
		@DisplayName("a done cycle does not wait for the pause, so the next signal is served (#1954)")
		fun doneCycleDoesNotWaitForThePause() {
			val signal = mockk<SnapshotSignal> { every { await() } returns true }
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)

			val processed = runBlocking { listOf(driver.runCycle(), driver.runCycle()) }

			assertThat(processed).containsExactly(true, true)
			assertThat(controller.awaitCalls, name = "waits for the pause").isEqualTo(0)
		}

		/** Accepted effect of #1954: the one signal that is pending at the pause starts one more cycle, never two. */
		@Test
		@DisplayName("pending signals start one cycle, so a pause lets at most one more start (#1954)")
		fun pendingSignalsStartOneCycle() {
			val signal = DefaultSnapshotSignal(awaitTimeoutMillis = 1L)
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, snapshotSignal = signal)
			repeat(3) { signal.signal() }

			val processed = runBlocking { List(4) { driver.runCycle() } }

			assertThat(processed).containsExactly(true, false, false, false)
			coVerify(exactly = 1) { planner.plan(any()) }
		}

		@Test
		@DisplayName("polling-mode runCycle (no signal) returns true on a normally-processed cycle")
		fun pollingModeReturnsTrueOnNormalCycle() {
			val processed = runBlocking { makeDriver().runCycle() }

			assertThat(processed).isTrue()
		}
	}

	// ── Simulation stopping while a cycle is in flight (Issue #1032) ───────────

	@Nested
	@DisplayName("Simulation stops while plan() is in flight")
	inner class SimStoppedMidCycle {
		/**
		 * Reproduces the #1032 timeline: a cycle's `plan()` call is still running when the
		 * simulation stops (e.g. natural completion, or a deadlock resolution elsewhere).
		 * Once `plan()` finally returns — however late — the cycle must not act as if the
		 * run were still live: no decision may be posted, and PACE must not run [SimulationController.awaitIfPaused]/
		 * [SimulationController.throttle] against a controller that may itself be pacing a dead run.
		 */
		@Test
		@DisplayName("discards the decision and skips ACT/PACE when isSimActive() went false during plan()")
		fun discardsDecisionWhenSimStoppedMidCycle() {
			var simActive = true
			coEvery { planner.plan(any()) } answers {
				// Simulate the simulation stopping while this cycle's plan() call was in flight.
				simActive = false
				listOf(HighLevelCommand.ApproveTrain("T1"))
			}
			val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, controller, isSimActive = { simActive })

			val processed = runBlocking { driver.runCycle() }

			assertThat(processed).isFalse()
			assertThat(commandQueue.drain()).isEmpty()
			assertThat(controller.awaitCalls).isEqualTo(0)
			assertThat(controller.throttleCalls).isEqualTo(0)
		}

		@Test
		@DisplayName("isSimActive defaults to always-true, so existing callers are unaffected")
		fun defaultIsSimActiveDoesNotAffectNormalCycle() {
			coEvery { planner.plan(any()) } returns listOf(HighLevelCommand.ApproveTrain("T1"))
			val driver = makeDriver()

			val processed = runBlocking { driver.runCycle() }

			assertThat(processed).isTrue()
			assertThat(commandQueue.drain()).containsExactly(HighLevelCommand.ApproveTrain("T1"))
			assertThat(controller.awaitCalls).isEqualTo(1)
			assertThat(controller.throttleCalls).isEqualTo(0)
		}
	}

	private companion object {
		/** The long cycle: a 30 s LLM timeout at the production speed 2.0. */
		const val LONG_CYCLE_SIM_SECONDS = 60.0
		const val CYCLES = 6

		/**
		 * The sim speed of the pacing tests: 20 instead of the production 2.0 keeps the long cycle
		 * at 3 s of wall clock (a 60 sim s gap is 3 s, not 30 s), and the defect does not depend on
		 * the speed ([PacingAfterLongCycle]'s KDoc).
		 */
		const val PACE_TEST_SPEED = 20.0
	}

	/**
	 * The shared scenario of [PacingAfterLongCycle]'s two tests: a sim thread that paces itself on
	 * the wall clock per [simTime], a [pacing] controller recording every throttle argument
	 * ([throttleDeltas]), a one-shot long first `plan()` ([LONG_CYCLE_SIM_SECONDS] at
	 * [PACE_TEST_SPEED] — the 30 s LLM shape) and [CYCLES] processed cycles, then the printed
	 * measurement, whatever only one test pins as [extraAssertions], and the shared pins: the
	 * processed-cycle count, the long cycle's sim-time gap, and no throttle argument at all (Issue #1618: the
	 * driver thread applies no rate).
	 */
	private fun pacedRunOfCyclesAfterOneLongPlan(
		scenario: String,
		simTime: () -> Double,
		pacing: SimulationController,
		throttleDeltas: List<Double>,
		extraAssertions: () -> Unit = {}
	) {
		every { perceptionPort.snapshot() } answers { emptySnapshot(simTime()) }
		val decidedAt = mutableListOf<Double>()
		coEvery { planner.plan(any()) } coAnswers {
			decidedAt += firstArg<DispatchObservation>().snapshot.simTime
			if (decidedAt.size == 1) Thread.sleep((LONG_CYCLE_SIM_SECONDS / PACE_TEST_SPEED * 1_000).toLong())
			listOf(HighLevelCommand.NoOp())
		}
		val driver = AgentLoopDriver(perceptionPort, planner, commandQueue, pacing)

		runProcessedCycles(driver, CYCLES)

		val periods = decidedAt.zipWithNext { a, b -> b - a }
		println("Issue #1340 $scenario: decidedAt=$decidedAt periods=$periods throttle=$throttleDeltas")
		extraAssertions()
		assertThat(decidedAt.size, "processed cycles").isEqualTo(CYCLES)
		// Cycle 2 sees the long cycle's gap; that gap is the cost of the long cycle itself.
		assertThat(periods[0], "sim time the long cycle took").isGreaterThan(LONG_CYCLE_SIM_SECONDS / 2)
		// Issue #1618: the driver thread applies no rate at all, so nothing is slept again on it.
		assertThat(throttleDeltas, "driver-thread throttle arguments").isEmpty()
	}

	// ── Helper: RecordingSimulationController ──────────────────────────────────

	/**
	 * Hand-written test double for [SimulationController] that records
	 * [awaitIfPaused] and [throttle] call counts and the last delta value.
	 */
	private class RecordingSimulationController : SimulationController {
		var awaitCalls: Int = 0
			private set

		var throttleCalls: Int = 0
			private set

		/** Speed multiplier reported by [currentSpeedMultiplier]; test-configurable. Defaults to 1.0x. */
		var speedMultiplier: Double = 1.0

		override suspend fun awaitIfPaused() {
			awaitCalls++
		}

		override fun throttle(simDeltaSeconds: Double) {
			throttleCalls++
		}

		override fun isPaused(): Boolean = false

		override fun pollStepEvent(): Boolean = false

		override fun pollStepTime(): Double? = null

		override fun requestPause() = Unit

		override fun requestResume() = Unit

		/** Reads of [currentSpeedMultiplier]: the driver thread prices nothing since Issue #1618. */
		var speedReads: Int = 0
			private set

		override fun currentSpeedMultiplier(): Double {
			speedReads++
			return speedMultiplier
		}
	}
}
