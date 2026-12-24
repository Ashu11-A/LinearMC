package io.linearmc.save

import io.linearmc.flush.FolderFlush
import io.linearmc.region.SafeFiles
import java.io.IOException
import java.nio.file.Path
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory

/** The chunk writes and the storages of the server. Called on any thread. */
interface SaveHost {
	/** Adds every chunk write that is waiting or running now, of any world and kind. */
	fun listInFlight(out: MutableList<Any>)

	/** [DONE] when the data of [task] is in the region file or a newer task replaced it, [FAILED] when the server has to write it again, else [PENDING]. */
	fun stateOf(task: Any): Int

	/** Forces every region, entity and POI storage to disk. */
	@Throws(IOException::class)
	fun flushStorages()

	companion object {
		const val PENDING = 0
		const val DONE = 1
		const val FAILED = -1
	}
}

// Why player files cannot be written yet, in the words of the log.
internal class Withheld(message: String) : IOException(message)

// The chunk writes that were in flight at one moment, and the wait for them.
internal class ChunkWrites(private val host: SaveHost) {
	private val tasks = ArrayList<Any>()
	private var limit = 0L
	private var start = 0L
	private var pause = 0L

	fun list() {
		tasks.clear()
		host.listInFlight(tasks)
	}

	// Begins a wait of at most millis.
	fun start(millis: Long) {
		limit = millis
		start = System.nanoTime()
		pause = 250
	}

	// Returns 0 when the region files have all of them, else how many microseconds to wait before the next call.
	fun poll(): Long {
		tasks.removeIf {
			val state = host.stateOf(it)
			if (state == SaveHost.FAILED) throw Withheld("a chunk write failed and is waiting for its retry")
			state == SaveHost.DONE
		}
		if (tasks.isEmpty()) return 0
		if (System.nanoTime() - start > TimeUnit.MILLISECONDS.toNanos(limit)) throw Withheld("${tasks.size} chunk I/O task(s) still running after $limit ms")
		pause = minOf(pause * 2, 20_000)
		return pause
	}

	// Waits for the writes that are in flight now.
	fun await(millis: Long) {
		list()
		start(millis)
		while (true) {
			val pause = poll()
			if (pause == 0L) return
			TimeUnit.MICROSECONDS.sleep(pause)
		}
	}
}

/**
 * Keeps player files behind their chunks. The rule:
 *
 * **A player file is replaced only after the chunks of its capture are on disk.**
 *
 * So after a crash an item that was put into a chest can exist twice, but it is never gone.
 * Inside a [begin] block the server saves the chunks of a region and then its players, whose files only stay in memory.
 * A thread of this object waits for those chunk writes, forces the storages to disk, and writes the files. If one of these steps fails it tries all of them again.
 * A save outside a block, like those of the stop, is written at once and has no such order.
 */
object CoupledSave {
	private const val SCOPE = "LINEAR and B_LINEAR region files (atomic rename + directory fsync) and ANVIL .mca files (forced flush fsyncs every open region file); " +
		"for ANVIL an in-place sector write can still tear on power loss and an oversized-chunk .mcc rename is not directory-synced"
	private val LOG = LoggerFactory.getLogger("LinearMC")
	private val DEBUG = java.lang.Boolean.getBoolean("linearmc.coupled-save.debug") // for scripts/coupled-order-check.py
	private val order = AtomicLong() // of captures and saves

	// When each region needs its next capture. Regions compare by identity and go away in a merge or split. Null is a server without regions.
	private val due = WeakHashMap<Any?, Long>()
	private val current = ThreadLocal<Capture?>()
	private val captures = ConcurrentHashMap.newKeySet<Capture>() // not finished yet
	private val waiting = ConcurrentHashMap<Path, PlayerFile>()
	private val locks = Array(64) { Any() } // held while a file is written, one for several paths
	private var worker = worker()
	@Volatile private var enabled = false
	@Volatile private var stopping = false
	@Volatile private var interval = 0L

	// Milliseconds. Tests use shorter ones.
	@Volatile internal var patience = 30_000L // for the chunk writes, in each attempt
	@Volatile internal var backoff = 1000L // after the first failure, then twice as much each time

	/** The values of `coupled-save.enabled` and `coupled-save.interval`. */
	@JvmStatic
	fun configure(enabled: Boolean, seconds: Long) {
		interval = TimeUnit.SECONDS.toNanos(maxOf(1, seconds))
		this.enabled = enabled
		if (!enabled) return
		LOG.info("Coupled save order on: players are saved after their region's chunks are durable, every {} s per region, or per server on a host without regions (periodic player autosave off)", seconds)
		LOG.info("Coupled save scope: {}", SCOPE)
	}

	/** Whether captures replace the periodic player save, also while the server stops. */
	@JvmStatic
	fun isEnabled(): Boolean = enabled

	/** Whether the server should make captures now. */
	@JvmStatic
	fun isActive(): Boolean = enabled && !stopping

	// Also true when it was turned off a moment ago and has files to write.
	internal fun isUsed() = enabled || !waiting.isEmpty()

	/** Whether it is time for a capture of [region], or of the whole server when null. True once per interval, and at once for a new region. */
	@JvmStatic
	fun isDue(region: Any?): Boolean {
		if (!isActive()) return false
		val now = System.nanoTime()
		synchronized(due) {
			val next = due[region]
			if (next != null && now - next < 0) return false
			due[region] = now + interval
			return true
		}
	}

	// Captures whose files wait because an attempt failed.
	internal fun withheld(): Int = captures.count { it.failures > 0 }

	/** Whether player files of this thread go to a capture. */
	@JvmStatic
	fun isCapturing(): Boolean = current.get() != null

	/** Begins a capture on this thread. Inside another one it joins that one. */
	@JvmStatic
	fun begin(host: SaveHost): Capture = Capture(host).also { if (!isCapturing()) current.set(it) }

	/** Adds a file to the capture of this thread. [backup] is where the previous save will go, or null to keep none. */
	@JvmStatic
	fun stage(target: Path, backup: Path?, data: ByteArray) {
		val capture = checkNotNull(current.get()) { "no coupled-save capture on this thread" }
		waiting.compute(key(target)) { path, known ->
			val file = known ?: PlayerFile(path)
			file.newest = Staged(file, order.incrementAndGet(), backup, data)
			capture.saves.add(file.newest)
			file
		}
	}

	/** The content of a file that is not written yet, or null. It is newer than the file on disk. */
	@JvmStatic
	fun staged(path: Path): ByteArray? = if (waiting.isEmpty()) null else waiting[key(path)]?.newest?.data

	private fun key(path: Path) = path.toAbsolutePath().normalize()

	private fun lock(path: Path) = locks[path.hashCode() and 63]

	// Runs a save made outside a capture. It replaces the ones that were staged before it began, but not one staged meanwhile.
	internal fun direct(path: Path, write: (Path) -> Unit) {
		val key = key(path)
		synchronized(lock(key)) {
			val number = order.incrementAndGet()
			write(key)
			waiting[key]?.let {
				it.written = number
				it.settle(number)
			}
		}
	}

	// Waits until the saves staged so far, or newer ones of the same files, are on disk.
	internal fun await(millis: Long) {
		val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
		val saves = waiting.values.mapTo(ArrayList()) { it.newest }
		while (true) {
			saves.removeIf { it.isSettled() }
			if (saves.isEmpty()) return
			check(System.nanoTime() - end < 0) { "${saves.size} coupled player save(s) still withheld after $millis ms (their region barrier keeps failing)" }
			Thread.sleep(2)
		}
	}

	/** First step of the stop: no more captures. */
	@JvmStatic
	fun beginStop() {
		stopping = true
	}

	/** Second step, after the last chunk save: gives the captures up to [millis] to end, and then writes what is left without waiting for its chunks. */
	@JvmStatic
	fun finishStop(millis: Long): Unit = SafeFiles.uninterrupted {
		stopping = true
		try {
			await(millis)
		} catch (e: Exception) { // even after an interrupt the files have to be written
			LOG.error("Coupled save: {}; writing the staged player files directly at stop", e.message ?: "$e")
		}
		worker.shutdown() // no interrupt, because that would close the region file in use
		try {
			if (!worker.awaitTermination(millis.coerceIn(1000, 5000), TimeUnit.MILLISECONDS)) LOG.error("Coupled save: the coupled-save thread did not stop in time")
		} catch (e: InterruptedException) {
			LOG.error("Coupled save: interrupted while the coupled-save thread stops", e)
		}
		waiting.values.forEach { it.newest.writeLast() }
		captures.clear()
	}

	// Back to the state before the first use, for tests.
	internal fun reset() {
		worker.shutdown()
		worker = worker()
		due.clear()
		captures.clear()
		waiting.clear()
		enabled = false
		stopping = false
		patience = 30_000
		backoff = 1000
	}

	private fun worker() = ScheduledThreadPoolExecutor(1) { Thread(it, "linear-coupled-save").apply { isDaemon = true } }
		.apply { executeExistingDelayedTasksAfterShutdownPolicy = false } // finishStop writes their files

	private fun run(capture: Capture) {
		val pause = capture.advance()
		if (pause > 0) try {
			worker.schedule({ run(capture) }, pause, TimeUnit.MICROSECONDS)
			return
		} catch (_: RejectedExecutionException) {
			// finishStop writes its files
		}
		captures.remove(capture)
	}

	// A player file with saves in memory. It leaves waiting together with the newest of them.
	internal class PlayerFile(val path: Path) {
		@Volatile lateinit var newest: Staged
		@Volatile var written = 0L // the number of the save in the file
		@Volatile var settled = 0L // the number of the last save that a crash cannot undo any more, or that was direct

		fun settle(number: Long) {
			waiting.compute(path) { _, known ->
				settled = maxOf(settled, number)
				if (known === this && newest.isSettled()) null else known
			}
		}
	}

	internal class Staged(private val file: PlayerFile, private val number: Long, private val backup: Path?, val data: ByteArray) {
		val path get() = file.path

		fun isNewest() = file.newest === this

		// Whether the file has this save or a newer one, so there is nothing to write any more.
		fun isOver() = file.written >= number

		fun isSettled() = file.settled >= number

		// Call it after the sync of the folder.
		fun settle() = file.settle(number)

		// Returns false when it is over already.
		fun write(): Boolean = synchronized(lock(path)) {
			if (isOver()) return false
			PlayerFiles.write(path, backup, data, force = true)
			file.written = number
			true
		}

		// For the stop, which has saved every chunk before.
		fun writeLast() {
			try {
				write()
				SafeFiles.sync(path.parent)
				settle()
			} catch (e: Exception) {
				LOG.error("Coupled save: could not write staged {} at stop", path, e)
			}
		}
	}

	/** The player files of one region, held back until the chunks saved before [close] are on disk. */
	class Capture internal constructor(private val host: SaveHost) : AutoCloseable {
		private val id = order.incrementAndGet()
		private val began = System.nanoTime()
		private val writes = ChunkWrites(host)
		private var listed = false // whether writes has the chunk writes to wait for
		private var polling = false
		internal val saves = ArrayList<Staged>()
		@Volatile internal var failures = 0
			private set

		/** Ends the capture and hands its files over. Does nothing for one that joined another. */
		override fun close() {
			if (current.get() !== this) return
			current.remove()
			if (saves.isEmpty()) return
			try {
				writes.list()
				listed = true
			} catch (e: Throwable) {
				LOG.warn("Coupled save: could not list chunk I/O in flight ({}); the barrier lists it again", e.toString())
			}
			captures.add(this)
			try {
				worker.execute { run(this) }
			} catch (_: RejectedExecutionException) { // the stop has ended
				captures.remove(this)
				saves.forEach { it.writeLast() }
			}
		}

		// Goes on as far as possible. Returns how many microseconds to wait before the next call, or 0 at the end.
		internal fun advance(): Long {
			if (saves.all { it.isOver() }) return 0
			try {
				if (!listed) writes.list()
				listed = true
				if (!polling) writes.start(patience)
				polling = true
				val pause = writes.poll()
				if (pause > 0) return pause
				// One barrier for all that are ready, the newest first, because it leaves less to write for the others.
				val ready = captures.filter { it === this || it.isReady() }.sortedByDescending { it.id }
				ready.first().barrier()
				// An older host may know a world that was removed since. Its folder is still registered if it could not be saved.
				val covered by lazy(LazyThreadSafetyMode.NONE) { FolderFlush.countUnsaved { FolderFlush.flushAll(true) } == 0 }
				for (capture in ready) try {
					if (capture !== ready.first() && !covered) capture.barrier()
					capture.write()
				} catch (e: Withheld) {
					if (capture === this) throw e // the others will find out themselves
				}
				return 0
			} catch (e: Throwable) {
				return retry(if (e is Withheld) e.message!! else "unexpected $e")
			}
		}

		// Whether its chunks are in the region files, so that the next barrier is enough for it too.
		private fun isReady() = try {
			listed && writes.poll() == 0L
		} catch (_: Throwable) {
			false
		}

		// Returns when the region files are on disk, with everything they were given before.
		private fun barrier() {
			val unsaved = try {
				FolderFlush.countUnsaved(host::flushStorages)
			} catch (e: Exception) {
				throw Withheld("forced region flush failed: $e")
			}
			if (unsaved > 0) throw Withheld("a Linear region flush failed during the barrier")
		}

		private fun write() {
			val time = System.currentTimeMillis()
			if (DEBUG) LOG.info("[coupled-save-debug] barrier capture={} endMs={} files={}", id, time, saves.size)
			val written = ArrayList<Staged>()
			var failure: Withheld? = null
			for (save in saves.asReversed()) try {
				if (!save.write()) continue
				written.add(save)
				if (DEBUG) LOG.info("[coupled-save-debug] write capture={} barrierEndMs={} ms={} file={}", id, time, System.currentTimeMillis(), save.path)
			} catch (e: Throwable) {
				failure = Withheld("writing ${save.path.fileName} failed: $e") // the other players do not wait for this one
			}
			written.mapTo(HashSet()) { it.path.parent }.forEach(SafeFiles::sync)
			written.forEach { it.settle() }
			if (failure != null) throw failure
		}

		private fun retry(reason: String): Long {
			saves.removeIf { it.isOver() || !it.isNewest() } // a newer capture tries for the others
			if (saves.isEmpty()) return 0
			polling = false
			listed = false // the server replaces a write that failed, so list them again
			val attempt = ++failures
			val delay = minOf(30_000, backoff shl minOf(attempt - 1, 15))
			if (attempt == 1 || attempt % 10 == 0) {
				val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began)
				if (seconds < 60) LOG.warn("Coupled save: {} player file(s) withheld ({}); attempt {}, retrying the region barrier in {} ms", saves.size, reason, attempt, delay)
				else LOG.error(
					"Coupled save: {} player file(s) withheld for {} s ({}); attempt {}, retrying the region barrier in {} ms. A crash now loses their progress since the last written file: " +
						"fix the region write failure (disk full, permissions) or turn coupled-save off", saves.size, seconds, reason, attempt, delay)
			}
			return TimeUnit.MILLISECONDS.toMicros(delay)
		}
	}
}
