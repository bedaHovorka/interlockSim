/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.gui

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File

/**
 * While a SEMI_AUTO row waits, the simulation clock advances and no `invokeAndWait` runs on the simulation thread
 * (Issue #1619; ADR part 1 §4). The SEMI_AUTO path is the row holder, the applier's row drain, the applier and the
 * routing thread that hold a row, and the dock panel; none of them names `invokeAndWait`, and the modal dialog of
 * Issue #806 is gone.
 */
@DisplayName("The SEMI_AUTO path has no invokeAndWait and no modal dialog (Issue #1619)")
class SemiAutoPathNoInvokeAndWaitArchitectureTest {
	private val path =
		listOf(
			"../core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/command/SemiAutoRowHolder.kt",
			"../dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/SemiAutoRowDrain.kt",
			"../dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/DispatchDecisionApplier.kt",
			"../dispatcher-agent/src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/routing/RoutingThread.kt",
			"src/main/kotlin/cz/vutbr/fit/interlockSim/gui/SemiAutoRowsPanel.kt",
			"src/main/kotlin/cz/vutbr/fit/interlockSim/gui/SimulationRunWiring.kt"
		).map(::File)

	@Test
	fun `no file of the SEMI_AUTO path names invokeAndWait`() {
		// A call, not the KDoc that says the path never makes one.
		val call = Regex("invokeAndWait\\s*[({]")
		val offenders = path.filter { call.containsMatchIn(it.readText()) }.map { it.name }

		assertThat(offenders).isEmpty()
	}

	@Test
	fun `the modal SEMI_AUTO dialog is gone`() {
		assertThat(File("src/main/kotlin/cz/vutbr/fit/interlockSim/gui/SemiAutoApprovalDialog.kt").exists()).isFalse()
		assertThat(
			File("../core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/sim/SemiAutoApprovalGateway.kt").exists()
		).isFalse()
	}
}
