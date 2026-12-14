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

/**
 * The runs whose two FATAL counts differ (Issue #1625): the in-run capture
 * ([DispatcherRunSnapshot.capturedFatalSimExceptionCount]) and the `aiSweep` log scan
 * ([DispatcherRunSnapshot.loggedFatalSimExceptionCount]), for every run that has both.
 *
 * The two count the same marker (`FatalExceptionScanner.FATAL_MARKER_PATTERN`) but see different text: Logback renders
 * a logged throwable as `<class name>: <message>`, without the marker, which only the in-run capture reads from the
 * throwable itself; an uncaught exception printed to standard error bypasses Logback, which only the log scan sees.
 * A difference is a fact for the reader of the report, not a verdict: neither count is the gate's.
 */
internal fun fatalCountMismatches(snapshots: List<DispatcherRunSnapshot>): List<DispatcherRunSnapshot> =
	snapshots.filter {
		val captured = it.capturedFatalSimExceptionCount
		val scanned = it.loggedFatalSimExceptionCount
		captured != null && scanned != null && captured != scanned
	}

/** Appends the cross-check section of [fatalCountMismatches] over every run of [reports] (Issue #1625). */
internal fun appendFatalCountCrossCheck(
	sb: StringBuilder,
	reports: List<ArmReport>
) {
	val mismatches = fatalCountMismatches(reports.flatMap { it.snapshots })
	sb.appendLine("## FATAL Count Cross-Check")
	sb.appendLine()
	if (mismatches.isEmpty()) {
		sb.appendLine("No run's in-run FATAL count differs from its log scan.")
		sb.appendLine()
		return
	}
	sb.appendLine(
		"> These runs counted a different number of FATAL `SimulationException`s inside the run than the log scan " +
			"found in their log. The in-run count also sees a logged throwable (Logback writes it without the " +
			"`[FATAL]` marker); the log scan also sees an uncaught exception printed to standard error."
	)
	sb.appendLine()
	sb.appendLine("| Arm | RunId | In-run count | Log-scan count |")
	sb.appendLine("|---|---|---|---|")
	for (snap in mismatches) {
		sb.appendLine(
			"| ${snap.arm} | ${snap.runId} | ${snap.capturedFatalSimExceptionCount} | " +
				"${snap.loggedFatalSimExceptionCount} |"
		)
	}
	sb.appendLine()
}
