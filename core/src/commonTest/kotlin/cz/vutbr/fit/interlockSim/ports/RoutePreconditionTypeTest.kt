/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP3.10 (#1465): the precondition values a planned route request carries, and the refusal that
 * reports a precondition no longer met at the drain.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.DenialStage
import kotlin.test.Test

class RoutePreconditionTypeTest {
	private fun precondition(snapshotTick: Long = 7L) =
		RoutePrecondition(
			snapshotTick = snapshotTick,
			routeKey = "S1-S2",
			fromName = "S1",
			sectionIds = listOf("(1,1)-(2,1)"),
			switchSettings = listOf(SwitchSetting("v1", RailSwitch.Conf.MAIN))
		)

	private fun denial(
		n: Long = 7L,
		d: Long = 9L,
		conflictAt: ConflictElement? = ConflictElement(ConflictKind.SECTION, "(1,1)-(2,1)", "T2")
	) = Denial.PreconditionChanged(
		DenialCode.PRECONDITION_CHANGED,
		"Precondition changed between tick $n and tick $d: section (1,1)-(2,1) is held by train 'T2'",
		blockedBy = listOf("T2"),
		conflictAt = conflictAt,
		n = n,
		d = d
	)

	@Test
	fun snapshotTickZeroRejected() {
		assertFailure { precondition(snapshotTick = 0L) }.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun emptySectionIdsRejected() {
		assertFailure {
			RoutePrecondition(7L, routeKey = null, fromName = "S1", sectionIds = emptyList(), switchSettings = emptyList())
		}.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun drainBeforeSnapshotRejected() {
		assertFailure { RouteRecheck(precondition(snapshotTick = 7L), drainTick = 6L) }
			.isInstanceOf(IllegalArgumentException::class)
		assertThat(RouteRecheck(precondition(snapshotTick = 7L), drainTick = 7L).drainTick).isEqualTo(7L)
	}

	@Test
	fun routeRequestResultGuardsCodeAndTicks() {
		val ok = RouteRequestResult.PreconditionChanged("T1", "S1", "S2", 7L, 9L, denial())
		assertThat(ok.denial.code).isEqualTo(DenialCode.PRECONDITION_CHANGED)
		assertThat(ok.denial.denialClass).isEqualTo(DenialClass.REPLAN)
		assertThat(ok.denial.stage).isEqualTo(DenialStage.COMMIT)
		assertThat((ok as RouteRequestResult.Denied).denial).isEqualTo(denial())

		assertFailure { RouteRequestResult.PreconditionChanged("T1", "S1", "S2", 6L, 9L, denial()) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure { RouteRequestResult.PreconditionChanged("T1", "S1", "S2", 7L, 8L, denial()) }
			.isInstanceOf(IllegalArgumentException::class)
		assertFailure {
			RouteRequestResult.PreconditionChanged("T1", "S1", "S2", 7L, 9L, Denial.Plain(DenialCode.CONFLICT, "x"))
		}.isInstanceOf(IllegalArgumentException::class)
	}

	@Test
	fun preconditionChangedDenialRequiresConflictAt() {
		assertFailure { denial(conflictAt = null) }.isInstanceOf(IllegalArgumentException::class)
	}
}
