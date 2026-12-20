/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1714 review round): the observer loop the concurrent-snapshot stress tests share.
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.assertThat
import assertk.assertions.isTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val OBSERVER_START_TIMEOUT_SECONDS = 30L

/**
 * What [observeWhile] saw: how many snapshots the observer built and the first one [observeWhile]'s
 * `isTorn` refused (`null` when none was), plus the value [observeWhile]'s `writer` returned.
 */
internal class ConcurrentObservation<S, R>(
	val observations: Long,
	val firstTorn: S?,
	val result: R
)

/**
 * Runs [writer] on this thread while a second thread keeps building snapshots with [snapshot], and returns the
 * first snapshot [isTorn] refused.
 *
 * The writer script usually runs in a few milliseconds. On a loaded CI machine the observer thread can be scheduled
 * only after the script ends, so a test would observe nothing. So the writer starts only after the first snapshot
 * exists. The observer is stopped and joined even when the start wait fails, or its loop spins for the rest of the
 * JVM.
 */
internal fun <S, R> observeWhile(
	snapshot: () -> S,
	isTorn: (S) -> Boolean,
	writer: () -> R
): ConcurrentObservation<S, R> {
	val stop = AtomicBoolean(false)
	val observations = AtomicLong(0L)
	val torn = AtomicReference<S?>()
	val firstObservation = CountDownLatch(1)
	val observer =
		Thread {
			while (!stop.get()) {
				val snap = snapshot()
				observations.incrementAndGet()
				firstObservation.countDown()
				if (isTorn(snap)) {
					torn.compareAndSet(null, snap)
					stop.set(true)
				}
			}
		}
	observer.start()
	val result: R
	try {
		assertThat(firstObservation.await(OBSERVER_START_TIMEOUT_SECONDS, TimeUnit.SECONDS), "observer started").isTrue()
		result = writer()
	} finally {
		stop.set(true)
		observer.join()
	}
	return ConcurrentObservation(observations.get(), torn.get(), result)
}
