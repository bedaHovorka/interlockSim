/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.ports.AdmissionOutcome

/**
 * An admission callback of a test without a loop: it admits every train it is asked for, after [record] saw the name.
 *
 * @since Issue #1923
 */
fun admitting(record: (String) -> Unit = {}): (String) -> AdmissionOutcome =
	{ train ->
		record(train)
		AdmissionOutcome.Admitted
	}
