/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.ReservationTargetPolicy
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import cz.vutbr.fit.interlockSim.testutil.semaphoreCandidates
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Unit tests for [NextHopResolver] (Issue #893, phase beta, task B1).
 *
 * Pure-function coverage of the underlying eligibility rule, independent of prompt rendering
 * (which [KoogDispatchAgentImplTest] covers): byte-for-byte the same precondition
 * [cz.vutbr.fit.interlockSim.sim.ReservationTargetPolicy.eligibleTarget] applies for
 * `RuleBasedDispatcher`, so a resolver bug here would mean the model is pointed at a route the
 * rule-based dispatcher itself would refuse.
 *
 * @since Issue #893 (phase beta, task B1)
 */
@DisplayName("NextHopResolver (Issue #893 phase beta, task B1)")
class NextHopResolverTest {
	private fun observation(
		innerBlockInputs: List<BlockInputObservation> = emptyList(),
		outerBlockInputs: List<BlockInputObservation> = emptyList()
	): DispatchObservation =
		DispatchObservation(
			snapshot = SimulationSnapshot.EMPTY,
			unapprovedTrains = emptyList(),
			innerBlockInputs = innerBlockInputs,
			outerBlockInputs = outerBlockInputs
		)

	/**
	 * [targetName] seeds the single available candidate the resolver must pick through
	 * [cz.vutbr.fit.interlockSim.sim.ReservationTargetPolicy] — `null` means the input reports
	 * no reservable target at all (Issue #1152).
	 */
	private fun input(
		towardSemaphoreName: String = "sem",
		targetName: String? = "nextSep",
		ownerTrainId: String? = "T1",
		isApproachingThisInput: Boolean = false,
		pathSetUpTowardThisInput: Boolean = false,
		pathAlreadyExtendedBeyond: Boolean = false,
		awaitingRouteExtension: Boolean = false,
		heldRouteEndName: String? = null,
		blockId: String = "block",
		state: TrackFacility.State = TrackFacility.State.OCCUPIED
	): BlockInputObservation =
		BlockInputObservation(
			blockId = blockId,
			towardSemaphoreName = towardSemaphoreName,
			candidateTargets = semaphoreCandidates(targetName),
			state = state,
			ownerTrainId = ownerTrainId,
			isApproachingThisInput = isApproachingThisInput,
			pathSetUpTowardThisInput = pathSetUpTowardThisInput,
			pathAlreadyExtendedBeyond = pathAlreadyExtendedBeyond,
			awaitingRouteExtension = awaitingRouteExtension,
			heldRouteEndName = heldRouteEndName
		)

	// ── Hop selection ────────────────────────────────────────────────────────

	@Test
	@DisplayName("returns Hop with the block's toward-signal and next-separator names when the input qualifies")
	fun resolvesHopFromQualifyingInput() {
		val qualifying =
			input(towardSemaphoreName = "doB1", targetName = "doB2", isApproachingThisInput = true)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(qualifying)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "doB1", toTargetName = "doB2"))
	}

	@Test
	@DisplayName("a RESERVED input qualifies via pathSetUpTowardThisInput, not just isApproachingThisInput")
	fun resolvesHopFromReservedPathSetUpInput() {
		// Issue #1461: a reachable state — pathSetUpTowardThisInput implies RESERVED (the shell's
		// implication); the case was built on OCCUPIED before the one state-keyed eligibility.
		val qualifying =
			input(
				towardSemaphoreName = "zA",
				targetName = "zB",
				pathSetUpTowardThisInput = true,
				state = TrackFacility.State.RESERVED
			)

		val outcome = NextHopResolver.resolve("T1", observation(outerBlockInputs = listOf(qualifying)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "zA", toTargetName = "zB"))
	}

	@Test
	@DisplayName("selection precedence: an earlier qualifying innerBlockInputs entry wins over a later outer one")
	fun innerListPrecedesOuterList() {
		val innerHop =
			input(towardSemaphoreName = "inner", targetName = "innerTarget", isApproachingThisInput = true)
		val outerHop =
			input(towardSemaphoreName = "outer", targetName = "outerTarget", isApproachingThisInput = true)

		val outcome =
			NextHopResolver.resolve(
				"T1",
				observation(innerBlockInputs = listOf(innerHop), outerBlockInputs = listOf(outerHop))
			)

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "inner", toTargetName = "innerTarget"))
	}

	@Test
	@DisplayName("selection precedence: list order within innerBlockInputs is preserved")
	fun listOrderWithinInnerIsPreserved() {
		val first =
			input(towardSemaphoreName = "first", targetName = "firstTarget", isApproachingThisInput = true)
		val second =
			input(towardSemaphoreName = "second", targetName = "secondTarget", isApproachingThisInput = true)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(first, second)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "first", toTargetName = "firstTarget"))
	}

	@Test
	@DisplayName("the hop follows the policy's destination preference: the train's own exit wins (Issue #1278)")
	fun hopTargetsTheTimetableExitWhenItIsAnAvailableCandidate() {
		val atExitSignal =
			input(towardSemaphoreName = "e32", isApproachingThisInput = true).copy(
				candidateTargets = listOf(inOutCandidate("east_exit_2", true), inOutCandidate("east_exit_1", true)),
				destinationName = "east_exit_1"
			)
		val obs = observation(innerBlockInputs = listOf(atExitSignal))

		assertThat(NextHopResolver.resolve("T1", obs))
			.isEqualTo(NextHopOutcome.Hop(fromSignalName = "e32", toTargetName = "east_exit_1"))
		assertThat(NextHopResolver.resolveAll(listOf("T1"), obs))
			.isEqualTo(mapOf("T1" to NextHopOutcome.Hop(fromSignalName = "e32", toTargetName = "east_exit_1")))
		val noDestination = observation(innerBlockInputs = listOf(atExitSignal.copy(destinationName = null)))
		assertThat(NextHopResolver.resolve("T1", noDestination))
			.isEqualTo(NextHopOutcome.Hop(fromSignalName = "e32", toTargetName = "east_exit_2"))
	}

	@Test
	@DisplayName("no hop while the train waits for its blocked own exit, the fallback at the bound (Issue #1299)")
	fun noHopWhileWaitingForTheOwnExitThenTheFallbackHop() {
		val waiting =
			input(towardSemaphoreName = "e32", isApproachingThisInput = true).copy(
				candidateTargets = listOf(inOutCandidate("east_exit_2", true), inOutCandidate("east_exit_1", false)),
				destinationName = "east_exit_1",
				destinationWaitSeconds = 0.0
			)
		val obs = observation(innerBlockInputs = listOf(waiting))

		assertThat(NextHopResolver.resolve("T1", obs)).isEqualTo(NextHopOutcome.NoSectionReservable)
		assertThat(NextHopResolver.resolveAll(listOf("T1"), obs))
			.isEqualTo(mapOf("T1" to NextHopOutcome.NoSectionReservable))
		val atBound =
			observation(
				innerBlockInputs =
					listOf(waiting.copy(destinationWaitSeconds = ReservationTargetPolicy.OWN_EXIT_WAIT_BOUND_SECONDS))
			)
		assertThat(NextHopResolver.resolve("T1", atBound))
			.isEqualTo(NextHopOutcome.Hop(fromSignalName = "e32", toTargetName = "east_exit_2"))
	}

	// ── Non-qualifying inputs ───────────────────────────────────────────────

	@Test
	@DisplayName("owner mismatch: an otherwise-qualifying input owned by a different train yields no hop")
	fun ownerMismatchYieldsNoHop() {
		val someoneElses =
			input(ownerTrainId = "OTHER", isApproachingThisInput = true, targetName = "target")

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(someoneElses)))

		assertThat(outcome).isEqualTo(NextHopOutcome.NoSectionReservable)
	}

	@Test
	@DisplayName("neither approaching nor path-set-up: a FREE-shaped input owned by the train yields no hop")
	fun neitherApproachingNorPathSetUpYieldsNoHop() {
		val neither =
			input(
				ownerTrainId = "T1",
				isApproachingThisInput = false,
				pathSetUpTowardThisInput = false,
				targetName = "target"
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(neither)))

		assertThat(outcome).isEqualTo(NextHopOutcome.NoSectionReservable)
	}

	@Test
	@DisplayName(
		"empty candidateTargets: an approaching input with no computed FREE target yields NoSectionReservable, not Hop"
	)
	fun nullTargetYieldsNoSectionReservable() {
		val noTarget = input(ownerTrainId = "T1", isApproachingThisInput = true, targetName = null)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(noTarget)))

		assertThat(outcome).isEqualTo(NextHopOutcome.NoSectionReservable)
	}

	@Test
	@DisplayName("pathAlreadyExtendedBeyond on every owned input yields RouteAlreadySet")
	fun allExtendedYieldsRouteAlreadySet() {
		val extended =
			input(
				ownerTrainId = "T1",
				isApproachingThisInput = true,
				targetName = "target",
				pathAlreadyExtendedBeyond = true
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(extended)))

		assertThat(outcome).isEqualTo(NextHopOutcome.RouteAlreadySet)
	}

	@Test
	@DisplayName("an extended input whose train awaits an extension yields the Hop, not RouteAlreadySet (Issue #1060)")
	fun extendedButAwaitingExtensionYieldsHop() {
		val standing =
			input(
				ownerTrainId = "T1",
				towardSemaphoreName = "zB",
				isApproachingThisInput = true,
				targetName = "doA1",
				pathAlreadyExtendedBeyond = true,
				awaitingRouteExtension = true
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(standing)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "zB", toTargetName = "doA1"))
	}

	@Test
	@DisplayName("an awaiting input whose pick is the held route end is not offered as a hop (Issue #1244)")
	fun awaitingInputPickingHeldRouteEndYieldsNoSectionReservable() {
		val standing =
			input(
				towardSemaphoreName = "zB",
				isApproachingThisInput = true,
				targetName = "doA1",
				pathAlreadyExtendedBeyond = true,
				awaitingRouteExtension = true,
				heldRouteEndName = "doA1"
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(standing)))

		assertThat(outcome).isEqualTo(NextHopOutcome.NoSectionReservable)
	}

	@Test
	@DisplayName("an awaiting input whose pick differs from the held route end still yields the Hop (Issue #1244)")
	fun awaitingInputPickingOtherTargetStillYieldsHop() {
		val standing =
			input(
				towardSemaphoreName = "zB",
				isApproachingThisInput = true,
				targetName = "doA2",
				pathAlreadyExtendedBeyond = true,
				awaitingRouteExtension = true,
				heldRouteEndName = "doA1"
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(standing)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "zB", toTargetName = "doA2"))
	}

	// The shell never produces heldRouteEndName without awaitingRouteExtension (the field's contract,
	// see BlockInputObservation) — this test exists as the mutation pin for the guard's
	// awaitingRouteExtension half: removing that conjunct must flip this test.
	@Test
	@DisplayName("a non-awaiting input whose pick equals the held route end is unchanged: still a Hop (Issue #1244)")
	fun nonAwaitingInputPickingHeldRouteEndIsUnchanged() {
		val approaching =
			input(
				towardSemaphoreName = "zB",
				isApproachingThisInput = true,
				targetName = "doA1",
				awaitingRouteExtension = false,
				heldRouteEndName = "doA1"
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(approaching)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "zB", toTargetName = "doA1"))
	}

	@Test
	@DisplayName("a mix of an extended and a qualifying owned input yields the qualifying input's Hop")
	fun mixedExtendedAndQualifyingYieldsHopNotRouteAlreadySet() {
		val extended =
			input(
				ownerTrainId = "T1",
				isApproachingThisInput = true,
				targetName = "doneTarget",
				pathAlreadyExtendedBeyond = true,
				blockId = "b1"
			)
		// Issue #1461: RESERVED, the reachable state of a set-up-toward input (was OCCUPIED before).
		val qualifying =
			input(
				ownerTrainId = "T1",
				pathSetUpTowardThisInput = true,
				targetName = "nextTarget",
				towardSemaphoreName = "nextSem",
				blockId = "b2",
				state = TrackFacility.State.RESERVED
			)

		val outcome = NextHopResolver.resolve("T1", observation(innerBlockInputs = listOf(extended, qualifying)))

		assertThat(outcome).isEqualTo(NextHopOutcome.Hop(fromSignalName = "nextSem", toTargetName = "nextTarget"))
	}

	@Test
	@DisplayName("a train with no owned input at all yields NoSectionReservable")
	fun noOwnedInputYieldsNoSectionReservable() {
		val outcome = NextHopResolver.resolve("T1", observation())

		assertThat(outcome).isEqualTo(NextHopOutcome.NoSectionReservable)
	}

	// ── Determinism ──────────────────────────────────────────────────────────

	@Test
	@DisplayName("resolving the same observation twice yields an equal outcome both times (determinism)")
	fun determinism() {
		val obs =
			observation(
				innerBlockInputs =
					listOf(input(towardSemaphoreName = "doB1", targetName = "doB2", isApproachingThisInput = true))
			)

		val first = NextHopResolver.resolve("T1", obs)
		val second = NextHopResolver.resolve("T1", obs)

		assertThat(first).isEqualTo(second)
	}

	// ── resolveAll: same-tick same-target dedup (Issue #834, SP2c.11, task 8) ──────────────────

	/**
	 * Coverage for [NextHopResolver.resolveAll], the cycle-scoped entry point that gives the
	 * per-cycle rendering the same same-tick `claimedSeparators` dedup
	 * [cz.vutbr.fit.interlockSim.sim.RuleBasedDispatcher.checkAllInputs] applies across trains —
	 * see that class's KDoc for the race [resolve] alone cannot see (each train resolved in
	 * isolation, no notion of another train's target this same cycle).
	 */
	@DisplayName("resolveAll (Issue #834, SP2c.11, task 8)")
	@Nested
	inner class ResolveAll {
		@Test
		@DisplayName("two trains whose owned inputs target the same separator: exactly one keeps the Hop")
		fun exactlyOneTrainKeepsTheHopWhenTargetsCollide() {
			val t1Input =
				input(
					towardSemaphoreName = "doB1",
					targetName = "sharedSep",
					ownerTrainId = "T1",
					isApproachingThisInput = true
				)
			val t2Input =
				input(
					towardSemaphoreName = "doC1",
					targetName = "sharedSep",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val obs = observation(innerBlockInputs = listOf(t1Input, t2Input))

			val outcomes = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)

			assertThat(outcomes["T1"]).isEqualTo(NextHopOutcome.Hop(fromSignalName = "doB1", toTargetName = "sharedSep"))
			assertThat(outcomes["T2"]).isEqualTo(NextHopOutcome.ClaimedByAnotherTrain(toTargetName = "sharedSep"))
		}

		@Test
		@DisplayName(
			"an awaiting-held-end input is denied by the guard without claiming its separator, which another train then hops to (Issue #1244)"
		)
		fun guardedAwaitingHeldEndInputDoesNotClaimItsSeparator() {
			// The guard lives in ReservationTargetPolicy.eligibleTarget, shared by resolve and
			// resolveAll; every other #1244 pin goes through resolve only. This one proves the shared
			// seam: T1's guard-failing input is skipped before the separator claim (the same order as
			// RuleBasedDispatcher.checkInput), so T1 keeps its awaiting outcome rather than
			// ClaimedByAnotherTrain, and T2 may still hop to the held end.
			val t1AwaitingHeldEnd =
				input(
					towardSemaphoreName = "doB1",
					targetName = "sharedSep",
					ownerTrainId = "T1",
					isApproachingThisInput = true,
					pathAlreadyExtendedBeyond = true,
					awaitingRouteExtension = true,
					heldRouteEndName = "sharedSep"
				)
			val t2Input =
				input(
					towardSemaphoreName = "doC1",
					targetName = "sharedSep",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val obs = observation(innerBlockInputs = listOf(t1AwaitingHeldEnd, t2Input))

			val outcomes = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)

			assertThat(outcomes["T1"]).isEqualTo(NextHopOutcome.NoSectionReservable)
			assertThat(outcomes["T2"]).isEqualTo(NextHopOutcome.Hop(fromSignalName = "doC1", toTargetName = "sharedSep"))
		}

		@Test
		@DisplayName("the winner is the train whose eligible input is first in innerBlockInputs+outerBlockInputs order")
		fun winnerIsEarlierInInputListOrderRegardlessOfTrainIdsArgumentOrder() {
			// T2's eligible input is listed first (innerBlockInputs before outerBlockInputs), so T2
			// wins even though "T1" is requested first in the trainIds argument -- the tie-break
			// mirrors RuleBasedDispatcher.checkAllInputs's fixed evaluation order, not caller order.
			val t2Input =
				input(
					towardSemaphoreName = "inner",
					targetName = "sharedSep",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val t1Input =
				input(
					towardSemaphoreName = "outer",
					targetName = "sharedSep",
					ownerTrainId = "T1",
					isApproachingThisInput = true
				)
			val obs = observation(innerBlockInputs = listOf(t2Input), outerBlockInputs = listOf(t1Input))

			val outcomes = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)

			assertThat(outcomes["T2"]).isEqualTo(NextHopOutcome.Hop(fromSignalName = "inner", toTargetName = "sharedSep"))
			assertThat(outcomes["T1"]).isEqualTo(NextHopOutcome.ClaimedByAnotherTrain(toTargetName = "sharedSep"))
		}

		@Test
		@DisplayName("two trains with different targets: both keep their Hop (dedup must not over-reach)")
		fun bothTrainsKeepTheirHopWhenTargetsDiffer() {
			val t1Input =
				input(
					towardSemaphoreName = "doB1",
					targetName = "sepA",
					ownerTrainId = "T1",
					isApproachingThisInput = true
				)
			val t2Input =
				input(
					towardSemaphoreName = "doC1",
					targetName = "sepB",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val obs = observation(innerBlockInputs = listOf(t1Input, t2Input))

			val outcomes = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)

			assertThat(outcomes["T1"]).isEqualTo(NextHopOutcome.Hop(fromSignalName = "doB1", toTargetName = "sepA"))
			assertThat(outcomes["T2"]).isEqualTo(NextHopOutcome.Hop(fromSignalName = "doC1", toTargetName = "sepB"))
		}

		@Test
		@DisplayName(
			"synthetic multi-eligible-input data: resolveAll takes the train's FIRST eligible input and " +
				"does not fall back to a later free one — the accepted divergence from checkAllInputs"
		)
		fun resolveAllShortCircuitsAtFirstEligibleInputPerTrainDivergingFromCheckAllInputsOnSyntheticData() {
			// Real-domain invariant: a train owns at most ONE eligible input per tick
			// (nextSemaphore is single-valued, isSetUpPath is directional — see NextHopResolver's
			// KDoc). This test deliberately violates it: T2 owns TWO both-eligible inputs. T1's
			// earlier input claims sepX first, so T2's first eligible input (→sepX) is already
			// claimed. resolveAll decides T2 at that first input and reports ClaimedByAnotherTrain,
			// never falling back to T2's second, still-free input (→sepY) — where
			// RuleBasedDispatcher.checkAllInputs (per-input, no per-train short-circuit) would skip
			// the claimed sepX and grant T2 a route to sepY. This divergence is accepted design (it
			// keeps resolve pure and the per-train outcome a single hop) and never arises on the
			// real topologies this dispatcher runs on.
			val t1Input =
				input(
					towardSemaphoreName = "doA1",
					targetName = "sepX",
					ownerTrainId = "T1",
					isApproachingThisInput = true
				)
			val t2FirstInput =
				input(
					towardSemaphoreName = "doB1",
					targetName = "sepX",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val t2SecondInput =
				input(
					towardSemaphoreName = "doB2",
					targetName = "sepY",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val obs = observation(innerBlockInputs = listOf(t1Input, t2FirstInput, t2SecondInput))

			val outcomes = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)

			assertThat(outcomes["T1"]).isEqualTo(NextHopOutcome.Hop(fromSignalName = "doA1", toTargetName = "sepX"))
			// T2 is decided at its first eligible input (doB1→sepX, already claimed); it does NOT
			// fall back to doB2→sepY — this is the point where resolveAll diverges from checkAllInputs.
			assertThat(outcomes["T2"]).isEqualTo(NextHopOutcome.ClaimedByAnotherTrain(toTargetName = "sepX"))
		}

		@Test
		@DisplayName("a single train is unaffected: resolveAll agrees with resolve for every existing outcome shape")
		fun singleTrainResolveAllAgreesWithResolve() {
			val hopInput =
				input(towardSemaphoreName = "doB1", targetName = "doB2", isApproachingThisInput = true)
			val extendedInput =
				input(
					ownerTrainId = "T1",
					isApproachingThisInput = true,
					targetName = "target",
					pathAlreadyExtendedBeyond = true
				)
			val noHopInput = input(ownerTrainId = "T1", targetName = "target")

			listOf(
				observation(innerBlockInputs = listOf(hopInput)),
				observation(innerBlockInputs = listOf(extendedInput)),
				observation(innerBlockInputs = listOf(noHopInput)),
				observation()
			).forEach { obs ->
				val single = NextHopResolver.resolve("T1", obs)
				val fromResolveAll = NextHopResolver.resolveAll(listOf("T1"), obs)["T1"]

				assertThat(fromResolveAll).isEqualTo(single)
			}
		}

		@Test
		@DisplayName("resolveAll on the same observation twice yields an equal map both times (determinism)")
		fun determinism() {
			val t1Input =
				input(
					towardSemaphoreName = "doB1",
					targetName = "sharedSep",
					ownerTrainId = "T1",
					isApproachingThisInput = true
				)
			val t2Input =
				input(
					towardSemaphoreName = "doC1",
					targetName = "sharedSep",
					ownerTrainId = "T2",
					isApproachingThisInput = true
				)
			val obs = observation(innerBlockInputs = listOf(t1Input, t2Input))

			val first = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)
			val second = NextHopResolver.resolveAll(listOf("T1", "T2"), obs)

			assertThat(first).isEqualTo(second)
		}
	}
}
