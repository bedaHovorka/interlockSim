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
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.sim.collision.CollisionWarning
import org.junit.jupiter.api.Test

/**
 * `EmergencyWarningSeverityTest` (Issue #1484 acceptance; ADR part 2 §2.6): each act of the emergency channel writes a
 * Warnings entry at WARNING, never CRITICAL (CRITICAL would pause the run and move the focus to the Warnings tab), that
 * names the train and the signal in English. The desktop half, that the Warnings tab does not take focus, is
 * `WarningPresenterTest`.
 *
 * Known gap named with the entry (TSE ruling on `TIMEOUT_WITH_EMERGENCY`, precision 3): in a later cycle that times out
 * with no post, the rule fallback can still set a route from the stopped signal and so lift its latch; #1413 removes
 * that fallback.
 */
class EmergencyWarningSeverityTest : EmergencyChannelFixture() {
	@Test
	fun `an emergency stop writes one WARNING entry naming the train and the signal`() {
		val warnings = mutableListOf<CollisionWarning>()
		environment.getCollisionServices().getCollisionDetectionService().onCollisionWarning { warnings += it }
		val (routeId, blocks) = route("A", "B")
		stand(blocks.first())

		emergencyCancel(routeId)

		val act = warnings.single() as CollisionWarning.EmergencyAct
		assertThat(act.severity).isEqualTo(CollisionWarning.Severity.WARNING)
		assertThat(act.trainId).isEqualTo(TRAIN)
		assertThat(act.signalName).isEqualTo("zA")
		assertThat(act.describe()).contains("train T1")
		assertThat(act.describe()).contains("signal zA")
		assertThat(act.describe()).contains("Emergency act by LLM")
	}
}
