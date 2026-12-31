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

import java.time.Duration

/**
 * The bound of an `/api/show` read that a mock server answers (Issue #1935). It guards against a hang and claims nothing
 * about speed: the first HTTP call of a test JVM loads the whole client, and beside a second build that alone took longer
 * than the 5 s of production. A test about the bound itself sets its own.
 */
internal val SHOW_READ_GUARD: Duration = Duration.ofSeconds(30)
