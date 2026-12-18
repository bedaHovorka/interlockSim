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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.UnsynchronizedAppenderBase
import cz.vutbr.fit.interlockSim.dispatcher.sweep.FatalExceptionScanner
import org.koin.core.scope.Scope
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

/**
 * Counts the FATAL `SimulationException`s one run logs, from inside the run (Issue #1625; rulings of kotlin-tech-lead,
 * 2026-12-12 and 2026-12-15 D1): a Logback appender on the root logger, [start]ed when the run starts and [stop]ped
 * when its context scope closes. It counts what the run's threads log in between, so a FATAL of a run thread that ended
 * before the run JSON is written is in the count.
 *
 * ## What is counted
 *
 * One per log event that carries a FATAL: its formatted message, or the `toString()` of its throwable, of a cause or
 * of a suppressed throwable of it, matches [FatalExceptionScanner.FATAL_MARKER_PATTERN] -- the one constant the
 * `aiSweep` log scan uses. The `toString()` is matched because it is the text the pattern was built on
 * (`SimulationException.toString()`, `<class>[FATAL]: <message> at time <t>`); Logback itself renders a logged
 * throwable as `<class name>: <message>` and so never shows the marker in the log file. That is why the log scan of
 * `aiSweep` can count fewer than this capture; the sweep report lists every run where the two differ.
 *
 * A FATAL printed by the JVM's uncaught-exception handler bypasses Logback and is not counted here; the log scan
 * sees it.
 *
 * ## Absent is not zero
 *
 * [snapshot] reads the count and the first message as one value ([Snapshot]): its count is `null` until [start] (not
 * measured), then the count, `0` included; its first message is the first matching text, trimmed, `null` while the
 * count is `null` or `0`. Both change in one atomic step, so a reader on another thread (the engine-liveness
 * watchdog's minimal run JSON) never sees a count without its first message.
 *
 * Per run: bound `scoped` in the simulation context's scope ([cz.vutbr.fit.interlockSim.di.runFatalCaptureModule]),
 * never `single`.
 *
 * ## Which threads are the run's
 *
 * The run thread calls [bound] around the run and its run-JSON write; it puts this capture's token in an
 * `InheritableThreadLocal`, and the appender counts an event only when the logging thread carries that token. A thread
 * created inside [bound] inherits the token, so the run's threads are counted:
 *
 * | Thread | Created by | Counted |
 * |---|---|---|
 * | the run thread (`main`; the GUI's `SimulationRunner-sim`), which runs every kDisco process | -- | yes, bound |
 * | the dispatcher driver thread (`DispatcherRuntime.start`) | the run thread, inside [bound] | yes, inherited |
 * | the routing thread (`RoutingThread.start`) | the driver thread | yes, inherited |
 * | shared pools (`Dispatchers.Default`/`IO`: engine guard, Koog) | the pool's first user | no; they log no FATAL |
 *
 * A thread created outside [bound] -- a test's leftover thread, the spinning thread of an earlier GUI run the
 * engine-liveness watchdog abandoned (it carries the old run's token), a pool thread with a stale token -- is never
 * counted: the filter can miss an event, never count another run's.
 */
class RunFatalCapture {
	/**
	 * The count and the first message of a capture at one moment.
	 *
	 * @property count The FATAL log events counted since [start]; `null` before it (not measured).
	 * @property firstMessage The first matching text since [start], trimmed; `null` when [count] is `null` or `0`.
	 */
	data class Snapshot(
		val count: Long?,
		val firstMessage: String?
	)

	private val counted = AtomicReference(Snapshot(0L, null))

	private val started = AtomicReference<FatalAppender?>(null)

	/** This capture's run token; the run's threads carry it in [RUN_TOKEN]. A new one per run ([start] after [stop]). */
	@Volatile
	private var token = Any()

	/** The count and the first message as one value; read it once per use (Issue #1625 review). */
	fun snapshot(): Snapshot = if (started.get() == null) NOT_MEASURED else counted.get()

	/**
	 * Attaches the appender to the root logger. A second call while attached keeps the count. A call after [stop]
	 * begins a new run on the same context: a fresh count and a fresh token, so a thread of the earlier run is not
	 * counted (Issue #1625 review; the GUI's Start again builds a fresh context anyway, `FreshContextPerStart`).
	 */
	fun start() {
		val root = rootLogger() ?: return
		val previous = started.get()
		if (previous != null && previous.isStarted) return
		val appender = FatalAppender()
		if (!started.compareAndSet(previous, appender)) return
		if (previous != null) {
			token = Any()
			counted.set(Snapshot(0L, null))
		}
		appender.context = root.loggerContext
		appender.name = APPENDER_NAME
		appender.start()
		root.addAppender(appender)
	}

	/** Detaches the appender; the [snapshot] stays readable. Idempotent, and a no-op before [start]. */
	fun stop() {
		val appender = started.get() ?: return
		rootLogger()?.detachAppender(appender)
		appender.stop()
	}

	/**
	 * Runs [block] with this capture's run token on the calling thread (the run thread), and restores the token the
	 * thread had before when it returns or throws. Threads created inside [block] inherit the token.
	 */
	fun <T> bound(block: () -> T): T {
		val previous = RUN_TOKEN.get()
		RUN_TOKEN.set(token)
		try {
			return block()
		} finally {
			if (previous == null) RUN_TOKEN.remove() else RUN_TOKEN.set(previous)
		}
	}

	private fun record(event: ILoggingEvent) {
		if (RUN_TOKEN.get() !== token) return
		val match = fatalText(event) ?: return
		counted.updateAndGet { Snapshot((it.count ?: 0L) + 1L, it.firstMessage ?: match.trim()) }
	}

	/** The appender that feeds [record]; one per [start]. Unsynchronized: [record] is lock-free, so no event waits. */
	private inner class FatalAppender : UnsynchronizedAppenderBase<ILoggingEvent>() {
		override fun append(eventObject: ILoggingEvent) {
			record(eventObject)
		}
	}

	companion object {
		/** The name of the appender on the root logger. */
		const val APPENDER_NAME: String = "RUN_FATAL_CAPTURE"

		/** The [snapshot] of a capture that never started. */
		private val NOT_MEASURED = Snapshot(null, null)

		/** The run token of the capture whose run the current thread belongs to; inherited by new threads. */
		private val RUN_TOKEN = InheritableThreadLocal<Any?>()

		/** Runs [block] [bound] to [capture], or plainly when there is none. */
		fun <T> boundTo(
			capture: RunFatalCapture?,
			block: () -> T
		): T = if (capture == null) block() else capture.bound(block)

		/** Starts the run-scoped capture of [scope], when the scope binds one; called by each JVM run start. */
		fun startIn(scope: Scope) {
			of(scope)?.start()
		}

		/**
		 * The run-scoped capture of [scope], or `null` when the scope binds none. Resolved by class and checked with
		 * `as?`, so a test double of a scope that answers with another object is no capture, not a failed cast.
		 */
		fun of(scope: Scope): RunFatalCapture? = scope.getOrNull<Any>(RunFatalCapture::class) as? RunFatalCapture

		private fun rootLogger(): Logger? =
			(LoggerFactory.getILoggerFactory() as? LoggerContext)?.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)

		/** The first text of [event] that matches the FATAL marker: its message, then its throwables; or `null`. */
		internal fun fatalText(event: ILoggingEvent): String? {
			val pattern = FatalExceptionScanner.FATAL_MARKER_PATTERN
			event.formattedMessage
				?.lineSequence()
				?.firstOrNull { pattern.containsMatchIn(it) }
				?.let { return it }
			return throwableTexts(event.throwableProxy).firstOrNull { pattern.containsMatchIn(it) }
		}

		/** The `toString()` of the throwable behind [proxy], its causes and its suppressed throwables. */
		private fun throwableTexts(proxy: IThrowableProxy?): Sequence<String> =
			sequence {
				val seen = HashSet<IThrowableProxy>()
				val pending = ArrayDeque<IThrowableProxy>()
				proxy?.let { pending.add(it) }
				while (pending.isNotEmpty()) {
					val next = pending.removeFirst()
					if (!seen.add(next)) continue
					yield((next as? ThrowableProxy)?.throwable?.toString() ?: "${next.className}: ${next.message}")
					next.cause?.let { pending.add(it) }
					next.suppressed?.let { pending.addAll(it) }
				}
			}
	}
}
