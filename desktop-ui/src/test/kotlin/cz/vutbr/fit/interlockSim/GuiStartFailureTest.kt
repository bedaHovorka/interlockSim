/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.isEqualTo
import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.EmptyContextException
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.AWTError

/** The texts of a failed GUI start that the tests through [Main] do not reach (Issue #1963). */
@DisplayName("The texts of a failed GUI start (#1963)")
class GuiStartFailureTest {
	private val usage = "Usage: exampleGui <name> <endTime> [seed]"

	@Test
	fun `the exit code of a failed GUI start is 2`() {
		assertThat(GUI_START_FAILED_EXIT_CODE).isEqualTo(2)
	}

	@Test
	fun `an editor that fails without a file names only the problem`() {
		assertThat(layoutStartFailure(arrayOf("edit"), EmptyContextException()))
			.isEqualTo(GuiStartFailure("Cannot Start", "Cannot start: The layout is empty."))
	}

	@Test
	fun `a layout without a cause names its own message, and a failure without a message its type`() {
		assertThat(layoutStartFailure(arrayOf("edit", "x.xml"), ContextCreationException("no line end")).text)
			.isEqualTo("Cannot open file \"x.xml\": no line end")
		assertThat(layoutStartFailure(arrayOf("edit", "x.xml"), IllegalStateException()).text)
			.isEqualTo("Cannot open file \"x.xml\": IllegalStateException")
	}

	@Test
	fun `an example that fails with good arguments names the problem`() {
		val args = arrayOf("exampleGui", "shuntingLoop", "60", "7")

		assertThat(exampleStartFailure(args, IllegalStateException("no track")))
			.isEqualTo(GuiStartFailure("Cannot Start Example", "Cannot start the example \"shuntingLoop\": no track\n$usage"))
		assertThat(exampleStartFailure(args, NumberFormatException("bad")).text)
			.isEqualTo("Cannot start the example \"shuntingLoop\": bad\n$usage")
		assertThat(exampleStartFailure(args.copyOf(2).requireNoNulls(), IllegalStateException("no track")).text)
			.isEqualTo("Cannot start the example \"shuntingLoop\": no track\n$usage")
	}

	@Test
	fun `a screen that does not answer counts as no display`() {
		assertThat(windowFailure(AWTError("no X11 server")).text)
			.isEqualTo("Cannot open a window: no display is available.")
	}
}
