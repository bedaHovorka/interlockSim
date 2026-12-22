/*
	Brno University of Technology
	Faculty of Information Technology

	BSc Thesis       2006/2007
	Railway Interlocking Simulator

	Shared recording operator-sink probe
*/

package cz.vutbr.fit.interlockSim.dispatcher.testutil

import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejection
import cz.vutbr.fit.interlockSim.dispatcher.OperatorRejectionSink

/**
 * The recording [OperatorRejectionSink] probe of the SEMI_AUTO row tests (Issue #1729, F6): one list per event, so a
 * drain's reported taken events, settled-stale refusals and rejections are read off directly.
 */
class OperatorRowEvents : OperatorRejectionSink {
	val rejected = mutableListOf<OperatorRejection>()
	val taken = mutableListOf<Boolean>()
	val stale = mutableListOf<Boolean>()

	override fun onOperatorRejected(rejection: OperatorRejection) {
		rejected += rejection
	}

	override fun onOperatorRowTaken(approved: Boolean) {
		taken += approved
	}

	override fun onOperatorRowStale(approved: Boolean) {
		stale += approved
	}
}
