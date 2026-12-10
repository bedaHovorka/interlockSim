/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.context.navigation.BlockEvent
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.RunEnded
import cz.vutbr.fit.interlockSim.sim.onRunEnded
import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestTopologies
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The run end is delivered whatever throws before it (Issue #1573): `DefaultSimulationContext.endRun`
 * delivers [RunEnded] even when the end-of-run contention flush throws, and the run-end delivery isolates
 * its listeners from each other -- an [Error] or an exception of an early listener does not keep the event
 * from the later ones. Listener order does not change. A plain exception stays contained (Issue #1361);
 * the first throwable that propagates (an [Error], kDisco's process control) leaves `run()` once every
 * listener has had the event, with the later ones added to it as suppressed.
 *
 * Since PR #1567 and PR #1569 a [RunEnded] subscriber closes the routing run and freezes the command
 * recording, so a skipped run end would leave both open.
 *
 * The cancellation-side twins of the shared-instance and containment pins live in
 * `MultiTrainLoopRunEndAccountingTest`; a change to the delivery contract must update both suites.
 *
 * @since Issue #1573
 */
class RunEndDeliveryIsolationTest : CommonKoinTestBase() {
	private companion object {
		const val END_TIME: Long = 60L
	}

	/** An [Error] a test injects; one class, so a test can tell its instances apart by identity. */
	private class InjectedError(
		message: String
	) : Error(message)

	private fun context(): DefaultSimulationContext =
		TestTopologies.linearPathWithSemaphoreSimulation(semaphoreAllowing = true).tracked().also { it.getInOuts() }

	/**
	 * Leaves one unresolved contention for the end-of-run flush: `train2` refused behind `train1`, which
	 * keeps its route, since no main process train touches either.
	 */
	private fun DefaultSimulationContext.seedUnresolvedContention() {
		val service = getRoutingServices().getPathReservationService()
		val (from, to) = getInOuts().toList()
		assertThat(service.reservePath("train1", from, to), name = "train1 reserves")
			.isInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(service.reservePath("train2", from, to), name = "train2 is refused")
			.isInstanceOf<PathReservationService.ReservationResult.AllPathsBlocked>()
	}

	@Test
	fun runEndedIsDeliveredWhenTheContentionFlushThrows() {
		val ctx = context()
		ctx.seedUnresolvedContention()
		val flushError = InjectedError("block-event listener error injected by the test")
		ctx.onBlockEvent { event ->
			if (event is BlockEvent.ReservationConflictDetected && event.atRunEnd) throw flushError
		}
		val seen = mutableListOf<RunEnded>()
		ctx.onRunEnded { seen += it }
		ctx.setMainProcess(MultiTrainLoop(ctx, endTime = END_TIME))

		val caught = runCatching { ctx.run() }

		assertThat(caught.exceptionOrNull(), name = "what left run()").isSameInstanceAs(flushError)
		assertThat(seen.size, name = "RunEnded deliveries after the throwing flush").isEqualTo(1)
		assertThat(ctx.lastRunEndTime, name = "the cleanup recorded the run-end time").isEqualTo(seen.single().time)
	}

	@Test
	fun aRunEndListenerErrorAfterAThrowingFlushIsCarriedAsSuppressedByTheFlushError() {
		val ctx = context()
		ctx.seedUnresolvedContention()
		val flushError = InjectedError("block-event listener error injected by the test")
		val listenerError = InjectedError("run-end listener error injected by the test")
		ctx.onBlockEvent { event ->
			if (event is BlockEvent.ReservationConflictDetected && event.atRunEnd) throw flushError
		}
		ctx.onRunEnded { throw listenerError }
		ctx.setMainProcess(MultiTrainLoop(ctx, endTime = END_TIME))

		val caught = runCatching { ctx.run() }

		assertThat(caught.exceptionOrNull(), name = "what left run()").isSameInstanceAs(flushError)
		assertThat(flushError.suppressedExceptions, name = "suppressed by the flush error")
			.isEqualTo(listOf<Throwable>(listenerError))
	}

	@Test
	fun anEarlyRunEndListenerErrorDoesNotKeepTheEventFromTheLaterOnes() {
		val ctx = context()
		val first = InjectedError("first run-end listener error injected by the test")
		val second = InjectedError("second run-end listener error injected by the test")
		val seen = mutableListOf<String>()
		var endTime: Double? = null
		ctx.onRunEnded {
			seen += "first"
			endTime = it.time
			throw first
		}
		ctx.onRunEnded {
			seen += "second"
			throw second
		}
		ctx.onRunEnded { seen += "last" }
		ctx.setMainProcess(MultiTrainLoop(ctx, endTime = END_TIME))

		val caught = runCatching { ctx.run() }

		assertThat(seen, name = "run-end listeners in order").isEqualTo(listOf("first", "second", "last"))
		assertThat(caught.exceptionOrNull(), name = "what left run()").isSameInstanceAs(first)
		assertThat(first.suppressedExceptions, name = "suppressed by the first").isEqualTo(listOf<Throwable>(second))
		assertThat(ctx.lastRunEndTime, name = "the cleanup ran").isEqualTo(endTime)
	}

	@Test
	fun aSharedRunEndErrorIsNotSuppressedByItself() {
		val ctx = context()
		val shared = InjectedError("shared run-end listener error injected by the test")
		ctx.onRunEnded { throw shared }
		ctx.onRunEnded { throw shared }
		ctx.setMainProcess(MultiTrainLoop(ctx, endTime = END_TIME))

		val caught = runCatching { ctx.run() }

		assertThat(caught.exceptionOrNull(), name = "what left run()").isSameInstanceAs(shared)
		assertThat(shared.suppressedExceptions, name = "suppressed by itself").isEmpty()
	}

	@Test
	fun anEarlyRunEndListenerExceptionIsContainedAndALaterErrorSurfaces() {
		val ctx = context()
		val later = InjectedError("later run-end listener error injected by the test")
		val seen = mutableListOf<String>()
		ctx.onRunEnded {
			seen += "failing"
			error("run-end listener failure injected by the test")
		}
		ctx.onRunEnded {
			seen += "erroring"
			throw later
		}
		ctx.onRunEnded { seen += "last" }
		ctx.setMainProcess(MultiTrainLoop(ctx, endTime = END_TIME))

		val caught = runCatching { ctx.run() }

		assertThat(seen, name = "run-end listeners in order").isEqualTo(listOf("failing", "erroring", "last"))
		assertThat(caught.exceptionOrNull(), name = "what left run()").isSameInstanceAs(later)
		assertThat(later.suppressedExceptions, name = "the contained failure is not carried").isEmpty()
	}

	@Test
	fun anEarlyRunEndListenerExceptionAloneLeavesRunNormally() {
		val ctx = context()
		val seen = mutableListOf<String>()
		ctx.onRunEnded {
			seen += "failing"
			error("run-end listener failure injected by the test")
		}
		ctx.onRunEnded { seen += "last" }
		ctx.setMainProcess(MultiTrainLoop(ctx, endTime = END_TIME))

		val caught = runCatching { ctx.run() }

		assertThat(caught.exceptionOrNull(), name = "what left run()").isNull()
		assertThat(seen, name = "run-end listeners in order").isEqualTo(listOf("failing", "last"))
	}

	/**
	 * The [deliverToEach] contract cell directly (Issue #1573 review): process control is held until
	 * every listener has had the event and rethrown then, a plain exception thrown after the [Error]
	 * stays contained instead of riding the held throwable as suppressed, and the delivery reaches the
	 * listeners after the failing one.
	 */
	@Test
	fun deliverToEachHoldsProcessControlUntilEveryListenerHasHadTheEvent() {
		val delivered = mutableListOf<String>()
		val heldError = InjectedError("listener error held for the listeners after it")
		val contained = mutableListOf<Exception>()

		val surfaced =
			assertFailsWith<InjectedError> {
				deliverToEach(
					listeners =
						listOf(
							{ delivered += "first" },
							{
								delivered += "second"
								throw heldError
							},
							{
								delivered += "third"
								throw IllegalStateException("plain exception injected by the test")
							},
							{ delivered += "fourth" }
						),
					event = Unit,
					onContained = { exception -> contained += exception }
				)
			}

		assertThat(delivered, name = "every listener had the event despite the held error")
			.isEqualTo(listOf("first", "second", "third", "fourth"))
		assertThat(contained.map { it.message }, name = "the later plain exception stayed contained")
			.isEqualTo(listOf("plain exception injected by the test"))
		assertThat(surfaced, name = "the first process control surfaced").isSameInstanceAs(heldError)
	}
}
