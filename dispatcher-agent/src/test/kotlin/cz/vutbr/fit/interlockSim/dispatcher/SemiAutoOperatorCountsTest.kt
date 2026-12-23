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
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.dispatcher.testutil.OperatorRowEvents
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The SEMI_AUTO rows the operator approved, and those taken past K without an approval, reach the run recorder as
 * separate events, each with its stale refusals (Issue #1729, F6): author `OPERATOR` alone cannot tell them apart,
 * so one end-of-run JSON could not judge a single step of the QA script.
 */
@DisplayName("SEMI_AUTO row approvals and expiries are reported apart (Issue #1729 F6)")
@Timeout(10, unit = TimeUnit.SECONDS)
class SemiAutoOperatorCountsTest {
	private val events = OperatorRowEvents()
	private val fixture = SemiAutoRowStaleAfterKTest.Fixture(events)

	@Test
	fun `an approved row committed in time is one approval and no stale`() {
		val id = fixture.holdAtN(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		fixture.rows.approve(id)

		fixture.step()

		assertThat(events.taken).containsExactly(true)
		assertThat(events.stale).isEmpty()
	}

	@Test
	fun `an approved row refused stale is an approved stale`() {
		val id = fixture.holdAtN(HighLevelCommand.ReservePath("T1", "zA", "doA1"))
		fixture.step()
		fixture.step()
		fixture.rows.approve(id)

		fixture.step()

		assertThat(events.taken).containsExactly(true)
		assertThat(events.stale).containsExactly(true)
	}

	@Test
	fun `a row never approved is an expiry and its stale refusal is an expired stale`() {
		fixture.holdAtN(HighLevelCommand.ApproveTrain("T1"))

		repeat(3) { fixture.step() }

		assertThat(events.taken).containsExactly(false)
		assertThat(events.stale).containsExactly(false)
	}
}
