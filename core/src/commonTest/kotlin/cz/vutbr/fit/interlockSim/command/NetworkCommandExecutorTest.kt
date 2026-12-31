/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): each low-level command reaches the port it names, with the drain's re-check.
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome
import cz.vutbr.fit.interlockSim.ports.EmergencyRouteState
import cz.vutbr.fit.interlockSim.ports.EmergencyWorld
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.NetworkActuatorPort
import cz.vutbr.fit.interlockSim.ports.ReleasedRouteState
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.RouteRecheck
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRenewal
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.TrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.testutil.admitting
import kotlin.test.Test

class NetworkCommandExecutorTest {
	private val author = ActionAuthor.LLM

	/** Records every call; answers a grant, an empty release and the [releaseByIdState] for a release by id. */
	private class RecordingPort(
		var releaseByIdState: ReleasedRouteState = ReleasedRouteState.LIVE,
		var switchMoves: Boolean = true,
		var renewLive: Boolean = true
	) : NetworkActuatorPort {
		val calls = mutableListOf<String>()

		/** The block ids every release reports as kept (Issue #1664); empty: nothing deferred. */
		var deferredIds: List<String> = emptyList()

		/** The refusal every release reports (an untrimmable PathInfo, Issue #1258); `null`: none. */
		var refusal: Denial? = null

		/** Every deferred-cancel registration (Issue #1664), with its author. */
		val registrations = mutableListOf<String>()

		override fun registerDeferredTrainCancel(
			trainName: String,
			author: ActionAuthor?
		) {
			registrations += "train($trainName, $author)"
		}

		override fun registerDeferredRouteCancel(
			routeId: String,
			author: ActionAuthor?
		) {
			registrations += "route($routeId, $author)"
		}

		override fun requestRoute(
			trainName: String,
			fromEndpointName: String,
			toEndpointName: String
		): RouteRequestResult {
			calls += "requestRoute($trainName, $fromEndpointName, $toEndpointName)"
			return RouteRequestResult.Reserved(trainName, blocksCount = 2)
		}

		override fun requestRoute(
			trainName: String,
			fromEndpointName: String,
			toEndpointName: String,
			recheck: RouteRecheck?
		): RouteRequestResult {
			calls += "requestRoute($trainName, $fromEndpointName, $toEndpointName, $recheck)"
			return RouteRequestResult.Reserved(trainName, blocksCount = 2)
		}

		override fun releaseRoute(trainName: String): Boolean = error("not called")

		override fun releaseRouteDetailed(trainName: String): RouteRelease {
			calls += "releaseRouteDetailed($trainName)"
			return RouteRelease(anyReleased = true, deferredBlockIds = deferredIds, refused = refusal)
		}

		override fun releaseRouteById(routeId: String): RouteRelease {
			calls += "releaseRouteById($routeId)"
			return RouteRelease(
				anyReleased = releaseByIdState == ReleasedRouteState.LIVE,
				deferredBlockIds = if (releaseByIdState == ReleasedRouteState.LIVE) deferredIds else emptyList(),
				refused = refusal,
				routeState = releaseByIdState
			)
		}

		override fun renewRouteById(routeId: String): RouteRenewal {
			calls += "renewRouteById($routeId)"
			if (!renewLive) return RouteRenewal(routeId)
			return RouteRenewal(routeId, trainId = "T1", renewals = 1, clocksRestarted = true)
		}

		override fun setSwitchPosition(
			switchName: String,
			position: RailSwitch.Conf
		): Boolean {
			calls += "setSwitchPosition($switchName, $position)"
			return switchMoves
		}

		override fun setSignalAspect(
			semaphoreName: String,
			signal: Signal,
			trainName: String?
		): Boolean = error("no low-level command sets a signal")
	}

	private val port = RecordingPort()
	private val admitted = mutableListOf<String>()
	private val holds = mutableListOf<Pair<String, HoldRelease>>()
	private val releases = mutableListOf<String>()

	/** Records every hold and release; [answer] is its answer to both. */
	private inner class RecordingLifecycle(
		var answer: HoldOutcome = HoldOutcome.Accepted
	) : TrainLifecyclePort {
		override fun hold(
			trainId: String,
			release: HoldRelease
		): HoldOutcome {
			holds += trainId to release
			return answer
		}

		override fun releaseHold(trainId: String): HoldOutcome {
			releases += trainId
			return answer
		}
	}

	private val lifecycle = RecordingLifecycle()

	private fun executor(
		trainLifecyclePort: TrainLifecyclePort? = lifecycle,
		switchConditions: SwitchConditionReader? = null
	) = NetworkCommandExecutor(port, admitting { admitted.add(it) }, trainLifecyclePort, switchConditions)

	@Test
	fun `a SetRoute without precondition calls today's three-argument request`() {
		val result =
			executor()
				.execute(
					LowLevelCommand.SetRoute("T1", "zB", "doA1", null, null, true, afterReleaseOf = null, author, 0L),
					4L,
					4L
				)

		assertThat(port.calls).containsExactly("requestRoute(T1, zB, doA1)")
		assertThat(result).isEqualTo(CommitResult.RouteRequested(RouteRequestResult.Reserved("T1", blocksCount = 2)))
	}

	@Test
	fun `a SetRoute with a precondition is re-checked at the drain tick`() {
		val precondition = RoutePrecondition(4L, "S1-S3", "S1", listOf("k3s"), emptyList())

		executor()
			.execute(
				LowLevelCommand.SetRoute("T1", "S1", "S3", "S1-S3", precondition, false, afterReleaseOf = null, author, 0L),
				4L,
				5L
			)

		assertThat(port.calls).containsExactly("requestRoute(T1, S1, S3, ${RouteRecheck(precondition, 5L)})")
	}

	@Test
	fun `RequestTrainRoute is today's endpoint request with no precondition`() {
		executor().execute(LowLevelCommand.RequestTrainRoute("T1", "A", "S1", author, 0L), 1L, 1L)

		assertThat(port.calls).containsExactly("requestRoute(T1, A, S1)")
	}

	@Test
	fun `ReleaseTrainRoutes is today's by-train release`() {
		val result = executor().execute(LowLevelCommand.ReleaseTrainRoutes("T2", author, 0L), 1L, 1L)

		assertThat(port.calls).containsExactly("releaseRouteDetailed(T2)")
		assertThat(result).isInstanceOf<CommitResult.RouteReleased>()
	}

	@Test
	fun `ReleaseRoute releases by route id`() {
		val result = executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 1L, 1L)

		assertThat(port.calls).containsExactly("releaseRouteById(R2)")
		assertThat(result).isInstanceOf<CommitResult.RouteReleased>()
	}

	@Test
	fun `a deferred ReleaseTrainRoutes is registered with its author for the kernel to complete`() {
		port.deferredIds = listOf("k1")

		executor().execute(LowLevelCommand.ReleaseTrainRoutes("T2", ActionAuthor.OPERATOR, 0L), 1L, 1L)

		assertThat(port.registrations).containsExactly("train(T2, OPERATOR)")
	}

	@Test
	fun `a deferred ReleaseRoute is registered with its author for the kernel to complete`() {
		port.deferredIds = listOf("k1")

		executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 1L, 1L)

		assertThat(port.registrations).containsExactly("route(R2, LLM)")
	}

	@Test
	fun `a deferred emergency cancel is registered with its author for the kernel to complete`() {
		port.deferredIds = listOf("k1")
		val world = OneRouteWorld()

		NetworkCommandExecutor(port, admitting { admitted.add(it) }, lifecycle, null, world)
			.executeEmergency(LowLevelCommand.EmergencyCancel("R3", author, 0L), 1L)

		assertThat(port.calls).containsExactly("releaseRouteById(R3)")
		assertThat(port.registrations).containsExactly("route(R3, LLM)")
	}

	@Test
	fun `a release that freed everything or was refused or found no live route registers nothing`() {
		executor().execute(LowLevelCommand.ReleaseTrainRoutes("T2", author, 0L), 1L, 1L)
		executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 1L, 1L)
		port.deferredIds = listOf("k1")
		port.refusal = Denial.Plain(DenialCode.RELEASE_REFUSED, "untrimmable")
		executor().execute(LowLevelCommand.ReleaseTrainRoutes("T2", author, 0L), 1L, 1L)
		executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 1L, 1L)
		port.refusal = null
		port.releaseByIdState = ReleasedRouteState.ENTERED
		executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 1L, 1L)

		assertThat(port.registrations).isEmpty()
	}

	/** One live, unentered route `R3` of `T3` from signal `S`; every write succeeds. */
	private class OneRouteWorld : EmergencyWorld {
		override fun route(routeId: String): EmergencyRouteState? = EmergencyRouteState("T3", "S", entered = false)

		override fun nextSignalOf(train: String): String? = "S"

		override fun emergencyStop(
			signal: String,
			train: String,
			drainTick: Long
		): Boolean = true

		override fun liftEmergencyStop(
			startName: String,
			drainTick: Long
		): Boolean = false

		override fun relatchEmergencyStop(startName: String) = Unit

		override fun announce(
			train: String,
			signal: String,
			author: ActionAuthor?,
			what: String
		) = Unit
	}

	@Test
	fun `a ReleaseRoute whose route went between N and D is refused PRECONDITION_CHANGED`() {
		port.releaseByIdState = ReleasedRouteState.UNKNOWN
		val freed = executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 3L, 4L)
		port.releaseByIdState = ReleasedRouteState.ENTERED
		val entered = executor().execute(LowLevelCommand.ReleaseRoute("R2", author, 0L), 3L, 4L)

		listOf(freed, entered).forEach { result ->
			val denial = (result as CommitResult.Refused).denial
			assertThat(denial).isInstanceOf<Denial.PreconditionChanged>()
			denial as Denial.PreconditionChanged
			assertThat(denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
			assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ROUTE, "R2"))
			assertThat(denial.n to denial.d).isEqualTo(3L to 4L)
		}
	}

	@Test
	fun `AdmitTrain admits the queued train`() {
		val result = executor().execute(LowLevelCommand.AdmitTrain("T4", author, 0L), 1L, 1L)

		assertThat(admitted).containsExactly("T4")
		assertThat(result).isEqualTo(CommitResult.Admitted)
	}

	@Test
	fun `an AdmitTrain that admits nobody is refused with its reason`() {
		val codes =
			AdmissionOutcome.Refused.entries.associateWith { refusal ->
				val result = NetworkCommandExecutor(port, { refusal }).execute(LowLevelCommand.AdmitTrain("T4", author, 0L), 1L, 1L)
				(result as CommitResult.Refused).denial.code
			}

		assertThat(codes).isEqualTo(
			mapOf(
				AdmissionOutcome.Refused.ALREADY_ADMITTED to DenialCode.APPROVE_REJECTED,
				AdmissionOutcome.Refused.NOT_QUEUED to DenialCode.APPROVE_REJECTED,
				AdmissionOutcome.Refused.CAPACITY_FULL to DenialCode.CAP_EXCEEDED_APPLY
			)
		)
	}

	@Test
	fun `a Hold reaches TrainLifecyclePort hold with its release`() {
		val release = HoldRelease.AtSimTime(112.5)

		val result = executor().execute(LowLevelCommand.Hold("T1", release, author, 0L), 1L, 1L)

		assertThat(holds).containsExactly("T1" to release)
		assertThat(result).isEqualTo(CommitResult.Held)
	}

	@Test
	fun `a give-way Hold reaches the port with its AfterTrainClears release`() {
		val release = HoldRelease.AfterTrainClears("T3", "S3")

		executor().execute(LowLevelCommand.Hold("T1", release, author, 0L), 1L, 1L)

		assertThat(holds).containsExactly("T1" to release)
	}

	@Test
	fun `a Hold the port refuses is refused with the port's denial`() {
		val denial = Denial.Plain(DenialCode.DROPPED_INVALID, "no signal left ahead")
		lifecycle.answer = HoldOutcome.Refused(denial)

		val result = executor().execute(LowLevelCommand.Hold("T1", HoldRelease.OnRelease, author, 0L), 1L, 1L)

		assertThat(result).isEqualTo(CommitResult.Refused(denial))
	}

	@Test
	fun `a Hold without a train-lifecycle port changes nothing`() {
		val result =
			executor(trainLifecyclePort = null)
				.execute(LowLevelCommand.Hold("T1", HoldRelease.AtSimTime(12.5), author, 0L), 1L, 1L)

		assertThat(result).isEqualTo(CommitResult.NoTrainLifecyclePort)
	}

	@Test
	fun `ReleaseHold reaches TrainLifecyclePort releaseHold`() {
		val result = executor().execute(LowLevelCommand.ReleaseHold("T1", author, 0L), 1L, 1L)

		assertThat(releases).containsExactly("T1")
		assertThat(result).isEqualTo(CommitResult.Done)
	}

	@Test
	fun `a ReleaseHold the port refuses is refused with the port's denial`() {
		val denial = Denial.Plain(DenialCode.NO_ROUTE_HELD, "Train 'T1' is not held")
		lifecycle.answer = HoldOutcome.Refused(denial)

		val result = executor().execute(LowLevelCommand.ReleaseHold("T1", author, 0L), 1L, 1L)

		assertThat(releases).containsExactly("T1")
		assertThat(result).isEqualTo(CommitResult.Refused(denial))
	}

	@Test
	fun `ReleaseHold without a train-lifecycle port is refused NO_ROUTE_HELD`() {
		val release = executor(trainLifecyclePort = null).execute(LowLevelCommand.ReleaseHold("T1", author, 0L), 1L, 1L)

		assertThat((release as CommitResult.Refused).denial.code).isEqualTo(DenialCode.NO_ROUTE_HELD)
		assertThat(holds).isEmpty()
	}

	@Test
	fun `RenewRoute reaches NetworkActuatorPort renewRouteById and is carried out on a live route`() {
		val result = executor().execute(LowLevelCommand.RenewRoute("R1", author, 0L), 1L, 1L)

		assertThat(port.calls).containsExactly("renewRouteById(R1)")
		assertThat(result).isEqualTo(CommitResult.Done)
	}

	@Test
	fun `a RenewRoute whose route died between N and D is refused PRECONDITION_CHANGED`() {
		port.renewLive = false

		val result = executor().execute(LowLevelCommand.RenewRoute("R1", author, 0L), 3L, 5L)

		val denial = (result as CommitResult.Refused).denial as Denial.PreconditionChanged
		assertThat(denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ROUTE, "R1"))
		assertThat(denial.n).isEqualTo(3L)
		assertThat(denial.d).isEqualTo(5L)
		assertThat(port.calls).containsExactly("renewRouteById(R1)")
	}

	@Test
	fun `a restricting command in the routing queue is refused and changes nothing`() {
		val cancel = executor().execute(LowLevelCommand.EmergencyCancel("R1", author, 0L), 1L, 1L)
		val hold = executor().execute(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L), 1L, 1L)

		assertThat((cancel as CommitResult.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat((hold as CommitResult.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(port.calls).isEmpty()
	}
}
