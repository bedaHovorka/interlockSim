/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import cz.vutbr.fit.interlockSim.persistence.RunRecordJsonWriter
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode

/**
 * Commit-stage denial codes that refuse no command (#1463 Q4/Q6, Issue #1258): today only `RELEASE_REFUSED`, a
 * route release that changes nothing until the train moves (class WAIT). Such an outcome is reported as a denial,
 * but it is neither a commit refusal ([DefaultDispatcherRunRecorder]'s `commitRefusalsByCode`) nor a hard failure
 * of its tick ([Sp2c21MetricsRecorder]'s `correct@1`). It is derived from the one `:core` definition
 * [RunRecordJsonWriter.NOT_COMMIT_REFUSALS] (minus the pacing outcome `STALE_SNAPSHOT`), so the views cannot drift.
 */
internal val NOT_A_REFUSED_COMMAND: Set<DenialCode> =
	RunRecordJsonWriter.NOT_COMMIT_REFUSALS - DenialCode.STALE_SNAPSHOT
