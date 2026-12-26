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
 *
 * ## The expected direction
 *
 * Nearly every FATAL is logged as a throwable, so the capture normally counts at least what the scan finds:
 * `captured >= scanned` is expected, and nearly every failed run is listed for it. Only `captured < scanned` is a
 * real discrepancy ([isFatalCountDiscrepancy]): the log holds a FATAL the run did not count -- an uncaught exception
 * printed to standard error, or a FATAL logged by a thread outside the run. A difference is a fact for the reader of
 * the report, not a verdict: neither count is the gate's.
 */
internal fun fatalCountMismatches(snapshots: List<DispatcherRunSnapshot>): List<DispatcherRunSnapshot> =
	snapshots.filter {
		val captured = it.capturedFatalSimExceptionCount
		val scanned = it.loggedFatalSimExceptionCount
		captured != null && scanned != null && captured != scanned
	}

/**
 * Whether [snapshot] counted fewer FATALs inside the run than its log scan found: the one direction of
 * [fatalCountMismatches] that is not expected (Issue #1625 review).
 */
internal fun isFatalCountDiscrepancy(snapshot: DispatcherRunSnapshot): Boolean {
	val captured = snapshot.capturedFatalSimExceptionCount ?: return false
	val scanned = snapshot.loggedFatalSimExceptionCount ?: return false
	return captured < scanned
}

/** Appends the cross-check section of [fatalCountMismatches] over every run of [reports] (Issue #1625). */
internal fun appendFatalCountCrossCheck(
	sb: StringBuilder,
	reports: List<ArmReport>
) {
	sb.appendLine("## FATAL Count Cross-Check")
	sb.appendLine()
	appendFatalCountRows(sb, reports.flatMap { it.snapshots })
}

/**
 * The body of the cross-check section over [snapshots]: one row per run of [fatalCountMismatches], each marked
 * `expected` (`captured > scanned`) or `**discrepancy**` ([isFatalCountDiscrepancy]), and the number of
 * discrepancies.
 */
internal fun appendFatalCountRows(
	sb: StringBuilder,
	snapshots: List<DispatcherRunSnapshot>
) {
	val mismatches = fatalCountMismatches(snapshots)
	if (mismatches.isEmpty()) {
		sb.appendLine("No run's in-run FATAL count differs from its log scan.")
		sb.appendLine()
		return
	}
	sb.appendLine(
		"> These runs counted a different number of FATAL `SimulationException`s inside the run than the log scan " +
			"found in their log. The in-run count also sees a logged throwable (Logback writes it without the " +
			"`[FATAL]` marker), so a higher in-run count is expected; only a lower one is a discrepancy: the log " +
			"holds a FATAL the run did not count (an uncaught exception printed to standard error)."
	)
	sb.appendLine()
	val discrepancies = mismatches.count { isFatalCountDiscrepancy(it) }
	if (discrepancies == 0) {
		sb.appendLine("No run counted fewer FATALs inside the run than its log scan found.")
	} else {
		val runs = if (discrepancies == 1) "1 run" else "$discrepancies runs"
		sb.appendLine("**$runs counted fewer FATALs inside the run than its log scan found.**")
	}
	sb.appendLine()
	sb.appendLine("| Arm | RunId | In-run count | Log-scan count | Direction |")
	sb.appendLine("|---|---|---|---|---|")
	for (snap in mismatches) {
		val direction = if (isFatalCountDiscrepancy(snap)) "**discrepancy**" else "expected"
		sb.appendLine(
			"| ${snap.arm} | ${snap.runId} | ${snap.capturedFatalSimExceptionCount} | " +
				"${snap.loggedFatalSimExceptionCount} | $direction |"
		)
	}
	sb.appendLine()
}
