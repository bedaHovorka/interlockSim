/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.10 (#1465): a route request carrying a precondition, through the port.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationRegistry
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import cz.vutbr.fit.interlockSim.sim.MultiTrainLoop
import cz.vutbr.fit.interlockSim.sim.separatorName
import cz.vutbr.fit.interlockSim.testutil.DRAINED_AT_TICK
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.PLANNED_AT_TICK
import cz.vutbr.fit.interlockSim.testutil.commitStateOf
import cz.vutbr.fit.interlockSim.testutil.passAndRelease
import cz.vutbr.fit.interlockSim.testutil.preconditionFromTwin
import cz.vutbr.fit.interlockSim.testutil.separatorNamed
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * [NetworkActuatorPort.requestRoute] with a [RouteRecheck] (Issue #1465, ruling R3/R4): the port resolves
 * the precondition's names, fails closed on a name it cannot resolve, and otherwise asks the kernel's
 * planned entry; with `null` it takes today's path, character for character.
 */
@Tag("integration-test")
class RoutePreconditionPortTest : KoinTestBase() {
	private lateinit var context: DefaultSimulationContext

	@BeforeEach
	fun loadContext() {
		context = loadVyhybnaContext().tracked()
	}

	private fun serviceOf(ctx: DefaultSimulationContext) = ctx.getRoutingServices().getPathReservationService()

	/** A precondition for `T` from [from] to [to] that today's commit needs, built on a fresh twin. */
	private fun fresh(
		from: String,
		to: String
	): RoutePrecondition = preconditionFromTwin(loadVyhybnaContext().tracked(), "T", from, to)

	private fun recheck(precondition: RoutePrecondition) = RouteRecheck(precondition, DRAINED_AT_TICK)

	private fun sectionId(
		first: String,
		second: String
	): String =
		sectionIdsOf(context)
			.entries
			.single { (block, _) ->
				// The perception port's name mapping, not a local copy of it: a separator name read the
				// same way it is read on the wire (Issue #1465 review).
				block.ends().mapNotNull { separatorName(it) }.toSet() ==
					setOf(first, second)
			}.value

	@Test
	fun stalePreconditionSectionFreedThenTakenCarriesNAndD() {
		val precondition = fresh("zA", "doB1")
		// At N, train B held the planned sections. Its tail freed them; then train C reserved through them.
		val svc = serviceOf(context)
		svc.reservePath("B", separatorNamed(context, "zA"), separatorNamed(context, "doB1"))
		context.scope
			.get<PathReservationRegistry>()
			.getBlocks("B")
			.toList()
			.forEach { svc.passAndRelease("B", it) }
		svc.reservePath("C", separatorNamed(context, "zA"), separatorNamed(context, "doB1"))
		val before = commitStateOf(context, "T")

		val result = DefaultNetworkActuatorPort(context).requestRoute("T", "zA", "doB1", recheck(precondition))

		assertThat(result).isInstanceOf<RouteRequestResult.PreconditionChanged>()
		val refused = result as RouteRequestResult.PreconditionChanged
		assertThat(refused.snapshotTick).isEqualTo(PLANNED_AT_TICK)
		assertThat(refused.drainTick).isEqualTo(DRAINED_AT_TICK)
		val denial = refused.denial as Denial.PreconditionChanged
		assertThat(denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(denial.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(denial.stage).isEqualTo(DenialStage.COMMIT)
		assertThat(denial.n).isEqualTo(PLANNED_AT_TICK)
		assertThat(denial.d).isEqualTo(DRAINED_AT_TICK)
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.SECTION, sectionId("zA", "vA"), "C"))
		assertThat(denial.blockedBy).isEqualTo(listOf("C"))
		// T's blocks, switches, cleared signals and PathInfo are unchanged.
		assertThat(commitStateOf(context, "T")).isEqualTo(before)
		assertThat(commitStateOf(context, "T").blocks).isEmpty()
		assertThat(commitStateOf(context, "T").pathInfo).isNull()
	}

	@Test
	fun freshPreconditionCommitsExactlyLikeNullPrecondition() {
		val twin = loadVyhybnaContext().tracked()
		val precondition = fresh("zA", "doB1")

		val planned = DefaultNetworkActuatorPort(context).requestRoute("T", "zA", "doB1", recheck(precondition))
		val today = DefaultNetworkActuatorPort(twin).requestRoute("T", "zA", "doB1")

		assertThat(planned).isInstanceOf<RouteRequestResult.Reserved>()
		assertThat(planned).isEqualTo(today)
		assertThat(commitStateOf(context, "T")).isEqualTo(commitStateOf(twin, "T"))
	}

	@Test
	fun freshPreconditionOfAnAlreadyOwnedRouteCommitsLikeNullPrecondition() {
		val twin = loadVyhybnaContext().tracked()
		val planTwin = loadVyhybnaContext().tracked()
		listOf(context, twin, planTwin).forEach {
			serviceOf(it).reservePath("T", separatorNamed(it, "zA"), separatorNamed(it, "doB1"))
		}
		val precondition = preconditionFromTwin(planTwin, "T", "zA", "doB1")

		val planned = DefaultNetworkActuatorPort(context).requestRoute("T", "zA", "doB1", recheck(precondition))
		val today = DefaultNetworkActuatorPort(twin).requestRoute("T", "zA", "doB1")

		assertThat(planned).isEqualTo(today)
		assertThat(commitStateOf(context, "T")).isEqualTo(commitStateOf(twin, "T"))
	}

	@Test
	fun throughRouteNotACandidateRefusesWithUnnamedRouteConflict() {
		// A through route carries no routeKey: asking over a pair whose candidates never match its
		// sections refuses with the route change, the conflict element stays nameless, and the reason
		// says "(through route)" — pinning both the kernel's wording and the port's mapping.
		val precondition = fresh("zA", "doB1").copy(routeKey = null)
		val before = commitStateOf(context, "T")

		val result = DefaultNetworkActuatorPort(context).requestRoute("T", "zA", "doB2", recheck(precondition))

		assertThat(result).isInstanceOf<RouteRequestResult.PreconditionChanged>()
		val refused = result as RouteRequestResult.PreconditionChanged
		val denial = refused.denial as Denial.PreconditionChanged
		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ROUTE, null))
		assertThat(denial.detail)
			.isEqualTo(
				"Precondition changed between tick 7 and tick 9: planned route (through route) " +
					"is not a route from 'zA' to 'doB2'"
			)
		assertThat(denial.blockedBy).isEmpty()
		assertThat(commitStateOf(context, "T")).isEqualTo(before)
	}

	/** A kernel double that answers today's request and records every call. */
	private fun recordingKernel(): PathReservationService =
		mockk<PathReservationService>(relaxed = true).also {
			every { it.reservePath(any(), any(), any(), any()) } returns
				PathReservationService.ReservationResult.NoPathExists()
		}

	@Test
	fun nullRecheckTakesTodaysPathAndNeverCallsPlannedEntry() {
		val kernel = recordingKernel()
		val zA = separatorNamed(context, "zA")
		val doB1 = separatorNamed(context, "doB1")

		DefaultNetworkActuatorPort(context, kernel).requestRoute("T", "zA", "doB1", null)

		verify(exactly = 1) { kernel.reservePath("T", zA, doB1, any()) }
		verify(exactly = 0) { kernel.reservePlannedPath(any(), any(), any(), any()) }
	}

	@Test
	fun threeArgumentFormDelegatesWithNullRecheck() {
		val seen = mutableListOf<RouteRecheck?>()
		val port =
			object : NetworkActuatorPort {
				override fun requestRoute(
					trainName: String,
					fromEndpointName: String,
					toEndpointName: String,
					recheck: RouteRecheck?
				): RouteRequestResult {
					seen += recheck
					return RouteRequestResult.Reserved(trainName, 1)
				}

				override fun releaseRoute(trainName: String): Boolean = false

				override fun setSwitchPosition(
					switchName: String,
					position: RailSwitch.Conf
				): Boolean = false

				override fun setSignalAspect(
					semaphoreName: String,
					signal: Signal,
					trainName: String?
				): Boolean = false
			}

		assertThat(port.requestRoute("T", "A", "B")).isEqualTo(RouteRequestResult.Reserved("T", 1))
		assertThat(seen).isEqualTo(listOf<RouteRecheck?>(null))
	}

	/** [precondition] through a port whose kernel must not be asked; returns the refusal's denial. */
	private fun failClosed(
		precondition: RoutePrecondition,
		from: String = "zA"
	): Denial {
		val kernel = recordingKernel()
		val result = DefaultNetworkActuatorPort(context, kernel).requestRoute("T", from, "doB1", recheck(precondition))

		verify(exactly = 0) { kernel.reservePath(any(), any(), any(), any()) }
		verify(exactly = 0) { kernel.reservePlannedPath(any(), any(), any(), any()) }
		assertThat(result).isInstanceOf<RouteRequestResult.PreconditionChanged>()
		return (result as RouteRequestResult.PreconditionChanged).denial
	}

	@Test
	fun unknownSectionIdFailsClosedAsSectionChange() {
		val good = fresh("zA", "doB1")
		val denial = failClosed(good.copy(sectionIds = good.sectionIds + "(0,0)-(0,1)"))

		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.SECTION, "(0,0)-(0,1)"))
		assertThat(denial.detail)
			.isEqualTo("Precondition changed between tick 7 and tick 9: section id (0,0)-(0,1) is unknown")
	}

	@Test
	fun unknownSwitchNameFailsClosedAsSwitchChange() {
		val good = fresh("zA", "doB1")
		val denial =
			failClosed(good.copy(switchSettings = good.switchSettings + SwitchSetting("vX", RailSwitch.Conf.MAIN)))

		assertThat(denial.conflictAt)
			.isEqualTo(ConflictElement(ConflictKind.SWITCH, "vX", required = RailSwitch.Conf.MAIN))
		assertThat(denial.detail).isEqualTo("Precondition changed between tick 7 and tick 9: switch vX is unknown")
	}

	@Test
	fun originNameDifferingFromRequestFailsClosed() {
		val denial = failClosed(fresh("zA", "doB1"), from = "doA1")

		assertThat(denial.conflictAt).isEqualTo(ConflictElement(ConflictKind.ENDPOINT, "zA"))
		assertThat(denial.detail).isEqualTo(
			"Precondition changed between tick 7 and tick 9: precondition origin 'zA' differs from the request origin 'doA1'"
		)
	}

	@Test
	fun requestingTrainExitedAnswersUnresolvedTrainBeforeRecheck() {
		val kernel = recordingKernel()
		// The requesting train has exited: the main process knows no train any more.
		val exited =
			mockk<DefaultSimulationContext>(relaxed = true).also {
				every { it.getInOuts() } returns context.getInOuts()
				every { it.getRailWayNetGrid() } returns context.getRailWayNetGrid()
				every { it.getRoutingServices() } returns context.getRoutingServices()
				every { it.mainProcess } returns
					mockk<MultiTrainLoop>(relaxed = true).also { loop -> every { loop.getApprovedTrains() } returns emptyList() }
			}

		val result = DefaultNetworkActuatorPort(exited, kernel).requestRoute("T", "zA", "doB1", recheck(fresh("zA", "doB1")))

		assertThat(result).isEqualTo(RouteRequestResult.UnknownTrain("T"))
		verify(exactly = 0) { kernel.reservePlannedPath(any(), any(), any(), any()) }
	}
}
