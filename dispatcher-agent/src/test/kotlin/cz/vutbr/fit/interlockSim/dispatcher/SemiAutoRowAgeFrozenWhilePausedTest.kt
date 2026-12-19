/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.SemiAutoRowState
import io.mockk.verify
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The operator's procedure at every speed (ADR part 1 §4; Issue #1619): pause, judge, approve, resume. K counts
 * control steps, so a pause, in which no control step runs, freezes the row's age however long it lasts in wall time.
 */
@DisplayName("A SEMI_AUTO row's age is frozen while the GUI is paused (Issue #1619)")
@Timeout(10, unit = TimeUnit.SECONDS)
class SemiAutoRowAgeFrozenWhilePausedTest {
	@Test
	fun `pause, approve, resume, and the row commits`() {
		val f = SemiAutoRowStaleAfterKTest.Fixture()
		val id = f.holdAtN(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		f.step()
		val ageAtPause =
			f.rows
				.views()
				.single()
				.ageSteps

		// Paused: no control step runs; wall time passes.
		Thread.sleep(PAUSE_MILLIS)
		assertThat(
			f.rows
				.views()
				.single()
				.ageSteps,
			name = "age frozen in the pause"
		).isEqualTo(ageAtPause)
		f.rows.approve(id)

		// Resumed: the first drain after the approval is D = N + 2, within K, whatever wall time the pause took.
		f.step()

		verify(exactly = 1) { f.networkActuator.requestRoute("T1", "zA", "doA1") }
		assertThat(
			f.rows
				.views()
				.single()
				.state
		).isEqualTo(SemiAutoRowState.COMMITTED)
		assertThat(
			f.outcomes
				.single()
				.authored.author
		).isEqualTo(ActionAuthor.OPERATOR)
	}

	private companion object {
		const val PAUSE_MILLIS = 300L
	}
}
