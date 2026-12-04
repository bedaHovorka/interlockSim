/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.10 (#1465): a planned request is granted its own route or refused, never another one.
 */
package cz.vutbr.fit.interlockSim.context.navigation

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.startsWith
import ch.qos.logback.classic.Level
import cz.ksimulantenbande.kdisco.SimulationEvent
import cz.vutbr.fit.interlockSim.objects.core.DynamicPathSeparator
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.sim.RunAccountingEvent
import cz.vutbr.fit.interlockSim.sim.conflict.ConflictDetectedEvent
import cz.vutbr.fit.interlockSim.testutil.commitStateOf
import cz.vutbr.fit.interlockSim.testutil.plannedRouteOf
import cz.vutbr.fit.interlockSim.testutil.preconditionFromTwin
import cz.vutbr.fit.interlockSim.testutil.separatorNamed
import cz.vutbr.fit.interlockSim.testutil.withLogOf
import cz.vutbr.fit.interlockSim.util.sectionIdsOf
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Candidate discovery of a planned request is restricted to the planned route (Issue #1465, ruling R1,
 * option F8(c)): the kernel grants the route the plan names or refuses; it never falls back to another
 * free candidate, which would commit a route nobody planned. A refusal touches nothing.
 *
 * `vyhybna.xml`: `zA -> B` has two candidates, over track 1 (`k1`, `doA1 - doB1`) and over track 2
 * (`k2`, `doA2 - doB2`); today's request takes track 1 first.
 */
@Tag("integration-test")
class PlannedRouteRestrictionTest : ReservationExpiryTestBase() {
	private val k1 by lazy { blockBetween("doA1", "doB1") }
	private val k2 by lazy { blockBetween("doA2", "doB2") }

	/** A plan for `T` over track 2: built on a twin where another train stands on track 1. */
	private fun planOverTrackTwo(): PlannedRoute {
		val twin = loadVyhybnaContext().tracked()
		val twinK1 =
			twin
				.getGraph()
				.values()
				.filterIsInstance<DynamicTrackBlock>()
				.single { block -> block.ends().mapNotNull { separatorNameOf(it) }.toSet() == setOf("doA1", "doB1") }
		twinK1.setUpPath(twinK1.ends().first() as DynamicPathSeparator, "Y")
		return plannedRouteOf(simulationContext, "T", "zA", "B", preconditionFromTwin(twin, "T", "zA", "B"))
	}

	private fun reservePlanned(
		from: String,
		to: String,
		planned: PlannedRoute
	) = service.reservePlannedPath(
		"T",
		separatorNamed(simulationContext, from),
		separatorNamed(simulationContext, to),
		planned
	)

	@Test
	fun plannedRouteIsTheOnlyCandidate() {
		val planned = planOverTrackTwo()
		// Both tracks are free, and today's request would take track 1.
		assertThat(planned.sections.map { it.block }).contains(k2)

		val result = reservePlanned("zA", "B", planned)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.Success>()
		val granted = (result as PathReservationService.ReservationResult.Success).reservedBlocks
		assertThat(granted).contains(k2)
		assertThat(granted).doesNotContain(k1)
	}

	@Test
	fun plannedRouteBlockedDoesNotFallBackToAlternative() {
		val planned = planOverTrackTwo()
		occupy(k2, "Y")

		val result = reservePlanned("zA", "B", planned)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.PreconditionChanged>()
		assertThat((result as PathReservationService.ReservationResult.PreconditionChanged).change)
			.isEqualTo(
				PreconditionChange(
					PreconditionChangeKind.SECTION,
					sectionIdsOf(simulationContext).getValue(k2),
					holder = "Y"
				)
			)
		// Track 1 was free, and it was not granted instead.
		assertThat(registry.getBlocks("T")).isEmpty()
	}

	@Test
	fun routeNotAmongCandidatesRefusesWithRoute() {
		val twin = loadVyhybnaContext().tracked()
		// The plan's sections run zA -> doB1, but the request names doB2 as its target.
		val planned = plannedRouteOf(simulationContext, "T", "zA", "doB2", preconditionFromTwin(twin, "T", "zA", "doB1"))

		val result = reservePlanned("zA", "doB2", planned)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.PreconditionChanged>()
		val refused = result as PathReservationService.ReservationResult.PreconditionChanged
		assertThat(refused.change).isEqualTo(PreconditionChange(PreconditionChangeKind.ROUTE, "zA-doB1"))
		assertThat(refused.reason).isEqualTo(
			"Precondition changed between tick 7 and tick 9: planned route zA-doB1 is not a route from 'zA' to 'doB2'"
		)
		assertThat(registry.getBlocks("T")).isEmpty()
	}

	@Test
	fun ownedSectionsPassTheRecheck() {
		// T holds zA -> doB1 and plans an extension from its end: the plan's origin bounds a held block.
		val twin = loadVyhybnaContext().tracked()
		twin.getRoutingServices().getPathReservationService().reservePath(
			"T",
			separatorNamed(twin, "zA"),
			separatorNamed(twin, "doB1")
		)
		val planned = plannedRouteOf(simulationContext, "T", "doB1", "B", preconditionFromTwin(twin, "T", "doB1", "B"))
		service.reservePath("T", separatorNamed(simulationContext, "zA"), separatorNamed(simulationContext, "doB1"))

		val result = reservePlanned("doB1", "B", planned)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.Success>()
		assertThat(commitStateOf(simulationContext, "T")).isEqualTo(commitStateOf(twin, "T"))
	}

	@Test
	fun refusalMutatesNothing() {
		val planned = planOverTrackTwo()
		val payloads = mutableListOf<Any?>()
		busListeners += { event -> if (event is SimulationEvent.Custom) payloads += event.payload }
		occupy(k2, "Y")
		lateinit var before: List<Any?>
		lateinit var after: List<Any?>
		lateinit var result: PathReservationService.ReservationResult

		atSimTimes(
			1.0 to {
				before = snapshot()
				result = reservePlanned("zA", "B", planned)
				after = snapshot()
			}
		)

		assertThat(result).isInstanceOf<PathReservationService.ReservationResult.PreconditionChanged>()
		assertThat(after).isEqualTo(before)
		assertThat(payloads.filterIsInstance<ConflictDetectedEvent>()).isEmpty()
		assertThat(payloads.filterIsInstance<RunAccountingEvent.ReservePathCalled>()).hasSize(1)
	}

	/** Every piece of state a refusal must leave as it found it. */
	private fun snapshot(): List<Any?> =
		listOf(
			commitStateOf(simulationContext, "T"),
			commitStateOf(simulationContext, "Y"),
			registry.getPathInfo("T"),
			(service as DefaultPathReservationService).blockedTrainIds(),
			service.openContentions()
		)

	@Test
	fun refusalLogsOutsideReservePathRefusedFamily() {
		val planned = planOverTrackTwo()
		occupy(k2, "Y")
		val lines = mutableListOf<Pair<Level, String>>()

		withLogOf(DefaultPathReservationService::class.java.name, Level.DEBUG) { kernel ->
			withLogOf(PreconditionRecheck::class.java.name, Level.DEBUG) { recheck ->
				reservePlanned("zA", "B", planned)
				lines += (kernel.list + recheck.list).map { it.level to it.formattedMessage }
			}
		}

		assertThat(lines.filter { it.second.startsWith("reservePath: refused") }).isEmpty()
		val recheckLines = lines.filter { it.second.startsWith("reservePlannedPath: precondition changed") }
		assertThat(recheckLines).hasSize(1)
		assertThat(recheckLines.single().first).isEqualTo(Level.INFO)
		assertThat(recheckLines.single().second)
			.startsWith("reservePlannedPath: precondition changed for 'T' (N=7, D=9): section ")
	}
}
