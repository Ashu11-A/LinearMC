package io.linearmc.save

import io.linearmc.flush.FolderFlush
import io.linearmc.region.SafeFiles
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import org.slf4j.LoggerFactory

/**
 * `save-all`, with a marker file that tells backup programs when a `save-all flush` is on disk: `linear-checkpoint/save-all.done` in the level folder.
 * The marker with an id is written only after every region file and player file of that save.
 */
object SaveBarrier {
	/** How long a `save-all flush` may wait for chunk writes and player files when no tick waits for it. */
	const val WAIT_MILLIS = 60_000L
	private val ID = Regex(""""id"\s*:\s*(\d+)""")
	internal var last = 0L

	/**
	 * Begins a `save-all`. Without [flush] it only counts the regions.
	 * [host] may be null when the server cannot list its chunk writes. After [waitMillis] the save counts as failed.
	 */
	@JvmStatic
	@Synchronized
	fun begin(level: Path, flush: Boolean, host: SaveHost?, waitMillis: Long): Ticket {
		val marker = marker(level)
		last = maxOf(last, stored(marker)) + 1
		return Ticket(marker, flush, last, host, waitMillis)
	}

	internal fun marker(level: Path): Path = level.resolve("linear-checkpoint").resolve("save-all.done")

	// The id in the marker of an earlier run, or 0.
	private fun stored(marker: Path): Long = try {
		ID.find(Files.readString(marker))?.groupValues?.get(1)?.toLong() ?: 0
	} catch (_: Exception) {
		0
	}

	@Synchronized
	internal fun write(marker: Path, text: String) {
		Files.createDirectories(marker.parent)
		SafeFiles.replace(marker) { Channels.newOutputStream(it).write(text.toByteArray()) }
	}
}

/** One running `save-all`. The server reports to it every task that saves a region. */
class Ticket internal constructor(private val marker: Path, private val flush: Boolean, private val id: Long, private val host: SaveHost?, private val waitMillis: Long) {
	private val start = System.currentTimeMillis()
	private val earlier = FolderFlush.failures.get()
	private val open = AtomicInteger(1) // one more than the tasks, until seal
	private val failed = AtomicInteger()
	private val regions = ConcurrentHashMap.newKeySet<Any>() // compare by identity
	@Volatile private lateinit var onDone: Consumer<SaveResult>

	/** Call it before scheduling a task. Each one needs a [done]. */
	fun queue() {
		open.incrementAndGet()
	}

	/** Whether this task is the first one of [region], and so has to save it. Always true for null. */
	fun claim(region: Any?): Boolean = regions.add(region ?: Any())

	/** Counts a region that could not be saved. */
	fun fail() {
		failed.incrementAndGet()
	}

	fun done() {
		if (open.decrementAndGet() > 0) return
		if (flush) Thread.ofPlatform().daemon().name("linear-save-$id").start { barrier(); finish() } else finish()
	}

	/** Call it after the last [queue]. [onDone] runs once, on a thread of this save with flush, else on the thread that ended the last task. */
	fun seal(onDone: Consumer<SaveResult>) {
		this.onDone = onDone
		done()
	}

	// Every task has ended, so every chunk is on its way. Each step runs even if the one before failed, to save as much as possible.
	private fun barrier() {
		val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
		if (host != null) attempt({ LOG.error("save-all {}: chunk writes did not land ({}); the marker reports failed", id, it.message ?: "$it") }) { ChunkWrites(host).await(minOf(waitMillis, CHUNK_MILLIS)) }
		val broken = { e: Throwable -> LOG.error("save-all {}: forced Linear barrier failed", id, e) }
		attempt(broken) { CoupledSave.await(TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()).coerceAtLeast(0)) }
		if (host != null) attempt(broken) { host.flushStorages() } // also the .mca files
		attempt(broken) { FolderFlush.flushAll(true) }
		failed.addAndGet((FolderFlush.failures.get() - earlier).toInt())
	}

	private inline fun attempt(report: (Throwable) -> Unit, action: () -> Unit) = try {
		action()
	} catch (e: Throwable) {
		failed.incrementAndGet()
		report(e)
	}

	private fun finish() {
		val end = System.currentTimeMillis()
		val failed = failed.get()
		var marked = false
		if (flush) try {
			SaveBarrier.write(marker, """{"id":$id,"startMs":$start,"endMs":$end,"regions":${regions.size},"failed":$failed}""" + "\n")
			marked = true
		} catch (e: Throwable) {
			LOG.error("save-all {}: could not write {}", id, marker, e)
		}
		val result = SaveResult(id, start, end, regions.size, failed, flush, marked)
		if (failed > 0) LOG.warn(result.summary()) else LOG.info(result.summary())
		try {
			onDone.accept(result)
		} catch (e: Throwable) {
			LOG.warn("save-all {}: completion callback failed", id, e)
		}
	}

	private companion object {
		const val CHUNK_MILLIS = 30_000L
		val LOG = LoggerFactory.getLogger("LinearMC")
	}
}

/** How a `save-all` ended. Do not trust it for a backup unless [failed] is 0 and it is [marked]. */
class SaveResult internal constructor(
	@JvmField val id: Long,
	@JvmField val startMillis: Long,
	@JvmField val endMillis: Long,
	@JvmField val regions: Int,
	/** Regions and files that could not be saved. */
	@JvmField val failed: Int,
	@JvmField val flush: Boolean,
	/** Whether the marker file was written. */
	@JvmField val marked: Boolean,
) {
	/** One line for the console and for who ran the command. */
	fun summary(): String {
		val marker = if (!flush) "" else if (marked) ", marker written" else ", MARKER NOT WRITTEN"
		return "save-all $id: $regions region(s), $failed failed, ${endMillis - startMillis} ms$marker"
	}
}
