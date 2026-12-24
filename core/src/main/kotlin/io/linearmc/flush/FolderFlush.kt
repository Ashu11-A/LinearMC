package io.linearmc.flush

import io.linearmc.region.LinearRegion
import io.linearmc.region.RegionStore
import io.linearmc.region.SafeFiles
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory

/** Called after a batch of saves, on the thread that ran it. */
fun interface FlushListener {
	/** [files] counts the regions of the batch, also the ones that failed. */
	fun flushed(folder: String, files: Int, micros: Long)
}

/**
 * Saves the regions of one storage folder: in the background when their first change is old enough, or at once in a forced flush.
 * A region that cannot be saved stays registered and is tried again.
 */
class FolderFlush private constructor(@JvmField val folder: Path) {
	@JvmField val stats = FolderStats()

	// This monitor guards the fields below. It is never held during I/O, and never taken with the slotLock of a region.
	// A region with changes is always in dirty or in saving, so a forced flush misses none.
	private val dirty = LinkedHashMap<RegionStore, Long>() // since when, the oldest first
	private val saving = HashMap<RegionStore, Int>() // how many threads are saving it
	private val unpacked = HashSet<LinearRegion>() // may have buckets to trim
	private var queued = false
	@Volatile private var evicted = false // the folder has another instance now, or none

	/** Registers a region that has changes to save. */
	fun mark(region: RegionStore) {
		val full = synchronized(this) {
			if (evicted) return@synchronized null
			dirty.putIfAbsent(region, System.nanoTime())
			dirty.size > LIMIT
		}
		if (full == null) return of(folder).mark(region)
		// On a worker this is a save that failed. Reacting to it would repeat it without a pause.
		if (full && !FlushPool.isWorker()) submit()
	}

	// Registers a region that has unpacked chunks which the pulse can drop later.
	@Synchronized
	internal fun watch(region: LinearRegion) {
		unpacked.add(region)
	}

	/**
	 * Saves the regions whose first change is older than `flush-frequency`.
	 * With [force], saves all of them and returns when every write accepted before the call is on disk, also those another thread is saving.
	 * A region that cannot be saved is counted in [stats] and stays registered.
	 */
	fun flush(force: Boolean) {
		val gone = synchronized(this) { evicted } // waits while it is leaving
		if (gone) folders[folder]?.flush(force) else if (force) barrier() else work(pressure = false)
	}

	private fun barrier() {
		check(!FlushPool.isWorker()) { "A forced flush on a thread of the flush pool could wait for itself" }
		val start = System.nanoTime()
		var files = 0
		val regions = synchronized(this) {
			files = dirty.size
			val regions = (dirty.keys + saving.keys).toTypedArray()
			for (region in regions) saving.merge(region, 1, Int::plus)
			dirty.clear()
			regions
		}
		if (regions.isEmpty()) return
		val unsaved = unsaved.get()
		pool.share(regions.size) { if (!save(regions[it])) unsaved?.incrementAndGet() }
		notify(files, start)
	}

	private fun submit() {
		synchronized(this) {
			if (queued || pool.stopping) return
			queued = true
		}
		val accepted = pool.submit {
			try {
				work(pressure = true)
			} finally {
				synchronized(this) { queued = false }
			}
		}
		if (!accepted) synchronized(this) { queued = false }
	}

	// Saves one region after the other, each at most once: a failed one gets a new time. Pressure is a queue over its limit.
	private fun work(pressure: Boolean) {
		val start = System.nanoTime()
		var files = 0
		while (true) {
			save(take(start - age, 0) ?: break)
			files++
		}
		while (pressure) {
			val region = take(start, LIMIT) ?: break
			files++
			if (!save(region)) break
		}
		notify(files, start)
	}

	// Moves the oldest region from dirty to saving, if it was marked before the deadline and more than spare are there.
	@Synchronized
	private fun take(deadline: Long, spare: Int): RegionStore? {
		if (dirty.size <= spare) return null
		val (region, since) = dirty.entries.first()
		if (since - deadline > 0) return null
		saving.merge(region, 1, Int::plus)
		dirty.remove(region)
		return region
	}

	// Waits when another thread is saving the region. Returns false when it failed.
	private fun save(region: RegionStore): Boolean = SafeFiles.uninterrupted {
		val saved = try {
			region.flush()
			true
		} catch (e: Throwable) {
			mark(region) // before it leaves saving, so it is always in one of the two
			stats.failed()
			failures.incrementAndGet()
			LOG.warn("Failed to flush linear region file for folder {}, will retry on next save", folder, e)
			false
		}
		synchronized(this) { saving.computeIfPresent(region) { _, threads -> if (threads == 1) null else threads - 1 } }
		saved
	}

	private fun notify(files: Int, start: Long) {
		if (files > 0) try {
			listener.flushed("$folder", files, (System.nanoTime() - start) / 1000)
		} catch (e: Throwable) {
			LOG.warn("A flush listener failed", e)
		}
	}

	private fun later() {
		val due = synchronized(this) { !dirty.isEmpty() && System.nanoTime() - dirty.values.first() >= age }
		if (due) submit()
	}

	// Leaves the registry only when nothing is left to save. A region marked after that goes to a new instance.
	private fun leave() {
		repeat(3) {
			barrier()
			synchronized(this) {
				if (!isDirty()) {
					folders.remove(folder, this)
					evicted = true
					aliases.values.removeIf { it === this }
					return
				}
			}
		}
		LOG.error("Some regions of {} are not saved yet. They stay in memory, and saving them will be tried again.", folder)
	}

	@Synchronized
	private fun isDirty() = !dirty.isEmpty() || !saving.isEmpty()

	@Synchronized
	private fun snapshot() = stats.snapshot(dirty.size)

	companion object {
		internal const val LIMIT = 512 // regions of a folder with changes in memory, before the oldest is saved early
		private val LOG = LoggerFactory.getLogger("LinearMC")
		private val folders = ConcurrentHashMap<Path, FolderFlush>() // by absolute path
		private val aliases = ConcurrentHashMap<Path, FolderFlush>() // by the path the server uses, which saves normalizing it every time
		private val unsaved = ThreadLocal<AtomicInteger?>()
		@Volatile private var listener = FlushListener { _, _, _ -> }
		@Volatile private var age = TimeUnit.SECONDS.toNanos(10)
		@Volatile internal var pool = FlushPool()

		// Saves that failed in any folder since the start.
		internal val failures = AtomicLong()

		// Runs action and returns how many regions its forced flushes could not save. Failures in other folders do not count.
		internal fun countUnsaved(action: () -> Unit): Int {
			val count = AtomicInteger()
			unsaved.set(count)
			try {
				action()
			} finally {
				unsaved.remove()
			}
			return count.get()
		}

		/** The one of [folder], created on the first call. */
		@JvmStatic
		fun of(folder: Path): FolderFlush {
			val known = aliases[folder]
			if (known != null && !known.evicted) return known
			val created = folders.computeIfAbsent(key(folder), ::FolderFlush)
			aliases[folder] = created
			pool.start(::pulse)
			return created
		}

		private fun key(folder: Path) = folder.toAbsolutePath().normalize()

		// The values of `flush-max-threads` and `flush-frequency`.
		internal fun configure(threads: Int, seconds: Long) {
			pool.resize(threads)
			age = TimeUnit.SECONDS.toNanos(seconds)
		}

		/** Flushes every folder on this thread, like [flush]. */
		@JvmStatic
		fun flushAll(force: Boolean) = folders.values.forEach { it.flush(force) }

		/** Saves the regions that are due in the background. */
		@JvmStatic
		fun flushLater() = folders.values.forEach { it.later() }

		private fun pulse() {
			for (folder in folders.values) synchronized(folder) { folder.unpacked.removeIf { !it.trim() } }
			flushLater()
		}

		// For a region that was closed, so nothing keeps it in memory.
		internal fun forget(folder: Path, region: LinearRegion) {
			val flush = folders[key(folder)] ?: return
			synchronized(flush) {
				flush.dirty.remove(region)
				flush.unpacked.remove(region)
			}
		}

		/** Saves everything in a folder that the server closes, and forgets the folder unless something cannot be saved. */
		@JvmStatic
		fun evict(folder: Path) {
			folders[key(folder)]?.leave()
		}

		@JvmStatic
		fun evictAll() = folders.values.forEach { it.leave() }

		/** Whether [folder] has, or may have, changes that are not on disk. */
		@JvmStatic
		fun isDirty(folder: Path?): Boolean = folder == null || folders[key(folder)]?.isDirty() == true

		/** Numbers of each folder, by its absolute path. */
		@JvmStatic
		fun snapshots(): Map<String, FolderSnapshot> = folders.entries.associate { "${it.key}" to it.value.snapshot() }

		/** Ends saving in the background. From now on only a forced flush saves. */
		@JvmStatic
		fun beginStop() = pool.stop()

		/** Ends the threads. Waits for running saves for up to 30 s. */
		@JvmStatic
		fun shutdown() = pool.shutdown()

		@JvmStatic
		fun setListener(listener: FlushListener) {
			this.listener = listener
		}
	}
}
