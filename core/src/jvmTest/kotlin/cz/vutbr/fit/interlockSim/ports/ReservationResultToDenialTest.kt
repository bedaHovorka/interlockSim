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
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.BlockedCandidate
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ClaimedSwitchPosition
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.GeometricFailure
import cz.vutbr.fit.interlockSim.context.navigation.PathReservationService.ReservationResult
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChange
import cz.vutbr.fit.interlockSim.context.navigation.PreconditionChangeKind
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.ports.denial.BlockedCandidateView
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.GeometricReason
import cz.vutbr.fit.interlockSim.testutil.coversEverySealedSubclassOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * The one mapping out of the kernel (Issue #968, owner ruling D7; merged in Issue #1464, SP3.1 #1456 Q8):
 * [ReservationResult.toRouteRequestResult] turns every [ReservationResult] subtype into exactly one
 * [RouteRequestResult] with its typed [Denial], with an exhaustive `when` and no `else`.
 *
 * Each `detail` is the text the port and the agent showed before #1464, byte for byte: the former
 * `RouteResponse.Denied.reason` strings for the four refusals the port used to word itself, and the kernel
 * reason for the others.
 *
 * [providerCoversEverySubtype] is the "a new variant cannot pass unnoticed" promise: adding a
 * [ReservationResult] subtype fails this class until [samples] names its expected mapping.
 */
@DisplayName("ReservationResult.toRouteRequestResult — one exhaustive kernel mapping with typed denials (#968, #1464)")
class ReservationResultToDenialTest {
	@ParameterizedTest(name = "{0}")
	@MethodSource("cz.vutbr.fit.interlockSim.ports.ReservationResultToDenialTest#samples")
	@DisplayName("each ReservationResult subtype maps to its RouteRequestResult and Denial")
	fun mapsEachSubtype(
		result: () -> ReservationResult,
		expected: RouteRequestResult
	) {
		assertThat(result().toRouteRequestResult("T1", "A", "B")).isEqualTo(expected)
	}

	@Test
	@DisplayName("the sample table covers every ReservationResult subtype")
	fun providerCoversEverySubtype() {
		assertThat(rows.map { it.result() }).coversEverySealedSubclassOf(ReservationResult::class)
	}

	@Test
	@DisplayName("a granted request has no denial")
	fun successHasNoDenial() {
		assertThat(ReservationResult.Success(emptyList()).toDenial("A", "B")).isEqualTo(null)
	}

	/** One table row: the result is built only when the row runs (see [block]). */
	private class Row(
		val label: String,
		val result: () -> ReservationResult,
		val expected: RouteRequestResult
	)

	companion object {
		/**
		 * Mock stubs do not survive from the argument provider into a later parameter row (they
		 * are cleared between test invocations), so each row builds its result — and the block
		 * mocks inside it — only when it runs.
		 */
		private fun block(name: String?): DynamicTrackBlock =
			mockk<DynamicTrackBlock>().also {
				every { it.name } returns name
			}

		private fun switch(name: String): DynamicRailSwitch =
			mockk<DynamicRailSwitch>().also {
				every { it.staticRef.getName() } returns name
			}

		private val rows =
			listOf(
				Row(
					"Success",
					{ ReservationResult.Success(listOf(block("U7"), block(null))) },
					RouteRequestResult.Reserved("T1", 2)
				),
				Row(
					"NoPathExists",
					{ ReservationResult.NoPathExists() },
					RouteRequestResult.NoRouteExists(
						"A",
						"B",
						Denial.Plain(DenialCode.NO_ROUTE_EXISTS, "No path exists: A → B")
					)
				),
				Row(
					"NoPathExists (facing signals, Issue #1402)",
					{ ReservationResult.NoPathExists(alternatives = listOf("S3", "S4")) },
					RouteRequestResult.NoRouteExists(
						"A",
						"B",
						Denial.Plain(
							DenialCode.NO_ROUTE_EXISTS,
							"No path exists: A → B",
							alternatives = listOf("S3", "S4")
						)
					)
				),
				Row(
					"RouteSearchInconclusive",
					{ ReservationResult.RouteSearchInconclusive(nodeBudget = 1, expandedNodes = 1, alternatives = listOf("S3")) },
					RouteRequestResult.RouteSearchInconclusive(
						"A",
						"B",
						Denial.Plain(
							DenialCode.ROUTE_SEARCH_INCONCLUSIVE,
							"Route search A → B stopped after 1 expanded nodes (budget 1); no answer about the pair",
							alternatives = listOf("S3")
						)
					)
				),
				Row(
					"AllPathsBlocked (no blocker list)",
					{ ReservationResult.AllPathsBlocked(attemptedPaths = 4) },
					RouteRequestResult.AllPathsBlocked(
						4,
						Denial.Contention(DenialCode.ALL_PATHS_BLOCKED, "All paths blocked (A → B, attempts: 4)")
					)
				),
				Row(
					"AllPathsBlocked (blocks and switch claims)",
					{
						val v3 = switch("V3")
						ReservationResult.AllPathsBlocked(
							attemptedPaths = 2,
							blockedBy =
								listOf(
									BlockedCandidate(
										candidateIndex = 0,
										blockedBlocks = linkedMapOf(block("U7") to "T2", block("U8") to null),
										lockedSwitches = linkedMapOf(v3 to "T3"),
										lockedSwitchPositions =
											linkedMapOf(v3 to ClaimedSwitchPosition(RailSwitch.Conf.MAIN, RailSwitch.Conf.BRANCH))
									),
									BlockedCandidate(1, linkedMapOf(block("U9") to "T3"), emptyMap())
								)
						)
					},
					RouteRequestResult.AllPathsBlocked(
						2,
						Denial.Contention(
							DenialCode.ALL_PATHS_BLOCKED,
							"All paths blocked (A → B, attempts: 2)",
							blockedBy = listOf("T2", "T3"),
							conflictAt = ConflictElement(ConflictKind.BLOCK, "U7", holder = "T2"),
							candidates =
								listOf(
									BlockedCandidateView(
										0,
										listOf(
											ConflictElement(ConflictKind.BLOCK, "U7", holder = "T2"),
											ConflictElement(ConflictKind.BLOCK, "U8", holder = null),
											ConflictElement(
												ConflictKind.SWITCH,
												"V3",
												holder = "T3",
												held = RailSwitch.Conf.MAIN,
												required = RailSwitch.Conf.BRANCH
											)
										)
									),
									BlockedCandidateView(1, listOf(ConflictElement(ConflictKind.BLOCK, "U9", holder = "T3")))
								)
						)
					)
				),
				Row(
					"Conflict (unnamed block)",
					{ ReservationResult.Conflict(block(null), "T2") },
					RouteRequestResult.Conflict(
						null,
						"T2",
						Denial.Contention(
							DenialCode.CONFLICT,
							"Block ? occupied by train T2",
							blockedBy = listOf("T2"),
							// The stable id of an unnamed block whose ends cannot be read.
							conflictAt = ConflictElement(ConflictKind.BLOCK, "unknown", holder = "T2")
						)
					)
				),
				Row(
					"NonContiguousStart",
					{ ReservationResult.NonContiguousStart("A", "T1 holds no block bounded by 'A'", listOf("S1", "S2")) },
					RouteRequestResult.OriginNotContiguous(
						"A",
						"T1 holds no block bounded by 'A'",
						Denial.Plain(
							DenialCode.ORIGIN_NOT_CONTIGUOUS,
							"T1 holds no block bounded by 'A'",
							alternatives = listOf("S1", "S2")
						)
					)
				),
				Row(
					"GeometricallyImpossible",
					{
						ReservationResult.GeometricallyImpossible(
							"START semaphore faces away",
							GeometricFailure(
								GeometricReason.REAR_FACING_START,
								candidateIndex = 0,
								element = "A",
								alternatives = listOf("S3"),
								detail = "START semaphore faces away"
							),
							count = 2
						)
					},
					RouteRequestResult.GeometricallyImpossible(
						"START semaphore faces away",
						Denial.Geometric(
							DenialCode.GEOMETRICALLY_IMPOSSIBLE,
							"START semaphore faces away",
							conflictAt = ConflictElement(ConflictKind.SIGNAL, "A"),
							alternatives = listOf("S3"),
							reason = GeometricReason.REAR_FACING_START,
							candidateIndex = 0,
							count = 2
						)
					)
				),
				Row(
					"DivergesFromHeldRoute",
					{ ReservationResult.DivergesFromHeldRoute("doB2", "new path starts at zA") },
					RouteRequestResult.DivergesFromHeldRoute(
						"doB2",
						"new path starts at zA",
						Denial.Plain(
							DenialCode.DIVERGES_FROM_HELD_ROUTE,
							"new path starts at zA",
							conflictAt = ConflictElement(ConflictKind.ROUTE_END, "doB2"),
							alternatives = listOf("doB2")
						)
					)
				),
				preconditionRow(
					"PreconditionChanged (origin)",
					PreconditionChange(PreconditionChangeKind.ORIGIN, "S1"),
					ConflictElement(ConflictKind.ENDPOINT, "S1")
				),
				preconditionRow(
					"PreconditionChanged (section)",
					PreconditionChange(PreconditionChangeKind.SECTION, "(1,1)-(2,1)", holder = "T2"),
					ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)", holder = "T2"),
					blockedBy = listOf("T2")
				),
				preconditionRow(
					"PreconditionChanged (switch)",
					PreconditionChange(
						PreconditionChangeKind.SWITCH,
						"V3",
						holder = "T3",
						held = RailSwitch.Conf.MAIN,
						required = RailSwitch.Conf.BRANCH
					),
					ConflictElement(
						ConflictKind.SWITCH,
						"V3",
						holder = "T3",
						held = RailSwitch.Conf.MAIN,
						required = RailSwitch.Conf.BRANCH
					),
					blockedBy = listOf("T3")
				),
				preconditionRow(
					"PreconditionChanged (route)",
					PreconditionChange(PreconditionChangeKind.ROUTE, "A-B"),
					ConflictElement(ConflictKind.ROUTE, "A-B")
				)
			)

		/** A precondition refusal at N=7, D=9 (Issue #1465): the change maps to `conflictAt`, a holder to `blockedBy`. */
		private fun preconditionRow(
			label: String,
			change: PreconditionChange,
			conflictAt: ConflictElement,
			blockedBy: List<String> = emptyList()
		) = Row(
			label,
			{ ReservationResult.PreconditionChanged(7L, 9L, change, "Precondition changed between tick 7 and tick 9: x") },
			RouteRequestResult.PreconditionChanged(
				"T1",
				"A",
				"B",
				7L,
				9L,
				Denial.PreconditionChanged(
					DenialCode.PRECONDITION_CHANGED,
					"Precondition changed between tick 7 and tick 9: x",
					blockedBy = blockedBy,
					conflictAt = conflictAt,
					n = 7L,
					d = 9L
				)
			)
		)

		@JvmStatic
		fun samples(): List<Arguments> = rows.map { Arguments.of(Named.of(it.label, it.result), it.expected) }
	}
}
