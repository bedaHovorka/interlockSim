/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.FakeHoldWorld
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * ADR part 2 §2.3 and §2.5 (owner ruling 2026-11-28): a hold whose `for_train` X will never pass `clear_of` P
 * is refused. X is on the far side of P: its tail has passed P, so no route-table chain from X's position to
 * its exit passes P.
 *
 * - At O (the tool pre-check) and at N (the translation) the refusal is `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN`,
 *   recorded with `tick` = N.
 * - At commit (D) the port refuses `DROPPED_INVALID` when X's tail passed P between N and D.
 *
 * Fixtures ([TranslatorFixtures]): T1 stands at S1; T2 holds R1 (S2 -> B); T3 has entered R3 (S3 -> B). Only
 * far-side fixtures are used here; the approach-side and straddle cases are `TrainLifecyclePortHoldReleaseTest`'s.
 */
class HoldClearOfNotAheadRefusedTest {
	private val farSide = HighLevelCommand.HoldTrain("T1", forTrain = "T3", clearOf = "S3")

	@Test
	fun `a clear_of behind for_train is refused at O by the pre-check`() {
		val refusal =
			CommandTranslator.preCheck(
				TranslatorFixtures.snapshot(tick = 4L),
				TranslatorFixtures.routeTable,
				farSide
			)

		assertThat(refusal).isNotNull()
		assertThat(refusal!!.denial.code).isEqualTo(DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN)
		assertThat(refusal.tick).isEqualTo(4L)
	}

	@Test
	fun `a clear_of behind for_train is refused at N with the tick N`() {
		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(tick = 6L),
				TranslatorFixtures.routeTable,
				listOf(farSide),
				ActionAuthor.LLM,
				cycleId = 1L,
				observedTick = 4L
			)

		assertThat(translation.batch.commands).isEmpty()
		val refusal = translation.refusals.single()
		assertThat(refusal.denial.code).isEqualTo(DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN)
		assertThat(refusal.tick).isEqualTo(6L)
	}

	@Test
	fun `a clear_of ahead of for_train is not refused`() {
		val ahead = HighLevelCommand.HoldTrain("T1", forTrain = "T2", clearOf = "S2")

		assertThat(CommandTranslator.preCheck(TranslatorFixtures.snapshot(), TranslatorFixtures.routeTable, ahead))
			.isNull()
	}

	@Test
	fun `for_train whose tail passed clear_of between N and D is refused DROPPED_INVALID at commit`() {
		val ahead = HighLevelCommand.HoldTrain("T1", forTrain = "T2", clearOf = "S2")
		val atN = TranslatorFixtures.snapshot(tick = 6L)
		val translated = CommandTranslator.translate(atN, TranslatorFixtures.routeTable, listOf(ahead), ActionAuthor.LLM, 1L)
		val hold = translated.batch.commands.single() as LowLevelCommand.Hold
		assertThat(hold.release).isEqualTo(HoldRelease.AfterTrainClears("T2", "S2"))
		// At D, T2 has entered R1 and runs on towards B: S2 is behind its tail.
		val atD =
			TranslatorFixtures.snapshot(
				tick = 7L,
				routes = listOf(TranslatorFixtures.r1.copy(entered = true), TranslatorFixtures.r3),
				perceptions =
					listOf(
						TranslatorFixtures.perception("T1", "S1"),
						TranslatorFixtures.perception("T2", "B", velocity = 5.0),
						TranslatorFixtures.perception("T3", "B", velocity = 5.0)
					)
			)
		val world =
			FakeHoldWorld().apply {
				active += setOf("T1", "T2", "T3")
				signalAhead["T1"] = "S1"
				aspects["S1"] = Signal.FREE
			}
		val port = DefaultTrainLifecyclePort(world, { atD }, { TranslatorFixtures.routeTable })

		val outcome = port.hold(hold.train, hold.release)

		assertThat((outcome as HoldOutcome.Refused).denial.code).isEqualTo(DenialCode.DROPPED_INVALID)
		assertThat(world.aspectWrites, name = "no STOP for a refused hold").isEmpty()
		assertThat(port.isHeld("T1")).isEqualTo(false)
	}

	@Test
	fun `the same hold commits when for_train is still on the approach side at D`() {
		val world =
			FakeHoldWorld().apply {
				active += setOf("T1", "T2", "T3")
				signalAhead["T1"] = "S1"
				aspects["S1"] = Signal.FREE
			}
		val port = DefaultTrainLifecyclePort(world, { TranslatorFixtures.snapshot() }, { TranslatorFixtures.routeTable })

		assertThat(port.hold("T1", HoldRelease.AfterTrainClears("T2", "S2"))).isEqualTo(HoldOutcome.Accepted)
		assertThat(world.aspectWrites).containsExactly(Triple("S1", Signal.STOP, "T1"))
	}
}
