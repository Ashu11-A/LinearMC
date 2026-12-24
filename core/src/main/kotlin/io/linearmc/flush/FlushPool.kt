package io.linearmc.flush

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory

// The threads that save regions. Each pool is created once: neither a new width nor a forced save replaces it.
internal class FlushPool {
	private val savers = pool("linear-flush-", 1)
	private val helpers = pool("linear-barrier-", HELPERS)
	private val pulse = Executors.newSingleThreadScheduledExecutor { Worker(it, "linear-pulse") }
	private var started = false

	// Once true, regions wait for the forced save of the stop.
	@Volatile var stopping = false
		private set

	fun resize(threads: Int) {
		savers.corePoolSize = maxOf(1, threads)
	}

	// Runs beat every second until stop. Only the first call does something.
	@Synchronized
	fun start(beat: () -> Unit) {
		if (started || stopping) return
		started = true
		pulse.scheduleWithFixedDelay({
			try {
				beat()
			} catch (e: Throwable) {
				LOG.warn("LinearMC flush heartbeat tick failed", e)
			}
		}, PERIOD, PERIOD, TimeUnit.MILLISECONDS)
		LOG.info("LinearMC: flush heartbeat started (every {} ms, age-gated by flush-frequency)", PERIOD)
	}

	@Synchronized
	fun stop() {
		stopping = true
		pulse.shutdown()
	}

	// Returns false when the task will never run.
	fun submit(task: Runnable): Boolean = execute(savers, task)

	// Runs work(0) until work(count - 1) on this thread and on helpers, and returns when all are done.
	fun share(count: Int, work: (Int) -> Unit) {
		val next = AtomicInteger()
		val left = CountDownLatch(count)
		val task = Runnable {
			while (true) {
				val i = next.getAndIncrement()
				if (i >= count) break
				try {
					work(i)
				} finally {
					left.countDown()
				}
			}
		}
		var free = minOf(count - 1, HELPERS)
		while (free > 0 && execute(helpers, task)) free--
		task.run()
		var interrupted = false
		while (true) try {
			left.await()
			break
		} catch (_: InterruptedException) {
			interrupted = true
		}
		if (interrupted) Thread.currentThread().interrupt()
	}

	// A pool refuses work after shutdown, and also when the system has no memory for another thread.
	private fun execute(pool: ThreadPoolExecutor, task: Runnable): Boolean = try {
		pool.execute(task)
		true
	} catch (_: Throwable) {
		false
	}

	// Finishes the saves that are running or waiting, for at most 30 s.
	fun shutdown() {
		stop()
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
		val pools = listOf(savers, helpers)
		pools.forEach { it.shutdown() }
		try {
			if (!pools.all { it.awaitTermination(end - System.nanoTime(), TimeUnit.NANOSECONDS) }) LOG.warn("Linear flush pool did not terminate within 30s. A region that it is still saving keeps its previous file if the server ends now.")
		} catch (e: InterruptedException) {
			Thread.currentThread().interrupt()
			LOG.warn("Interrupted while awaiting linear flush pool termination", e)
		}
	}

	private class Worker(task: Runnable, name: String) : Thread(task, name) {
		init {
			isDaemon = true
		}
	}

	companion object {
		private const val PERIOD = 1000L
		private val HELPERS = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(2, 4)
		private val LOG = LoggerFactory.getLogger("LinearMC")

		fun isWorker(): Boolean = Thread.currentThread() is Worker

		// The maximum is never reached, because the queue has no limit. Idle threads end after a minute.
		private fun pool(name: String, width: Int): ThreadPoolExecutor {
			val count = AtomicInteger()
			val pool = ThreadPoolExecutor(width, Int.MAX_VALUE, 60, TimeUnit.SECONDS, LinkedBlockingQueue()) { Worker(it, name + count.incrementAndGet()) }
			pool.allowCoreThreadTimeOut(true)
			return pool
		}
	}
}
