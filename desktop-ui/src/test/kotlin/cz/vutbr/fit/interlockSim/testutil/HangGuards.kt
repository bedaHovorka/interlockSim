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

/**
 * The longest time that a test waits for something that must happen, for example a latch, a join or a poll with a
 * deadline (Issue #1935). It guards against a hang and claims nothing about speed: on a loaded machine a wait of a few
 * seconds runs out although nothing is broken.
 *
 * The waits of one test together stay below the default timeout of a test method (180 s, `desktop-ui/build.gradle.kts`),
 * so that the wait fails first, with its own message; a hold may equal the timeout, because it releases, also on a
 * failure. A test needs no `@Timeout` of its own.
 */
const val HANG_GUARD_SECONDS = 30L

/** [HANG_GUARD_SECONDS] in milliseconds, for `Thread.join` and polling loops. */
const val HANG_GUARD_MILLIS = HANG_GUARD_SECONDS * 1_000L

/**
 * How long a fake run holds until the test releases it (Issue #1935). A hold must outlast every wait of its test, so it
 * is as long as the default timeout of a test method. Each test releases its hold, also after a failure.
 */
const val HOLD_GUARD_SECONDS = 180L
