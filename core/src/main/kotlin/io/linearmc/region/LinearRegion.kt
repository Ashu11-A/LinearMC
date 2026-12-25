package io.linearmc.region

import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.layout.Bucket
import io.linearmc.layout.BucketCodec
import io.linearmc.layout.BucketLayout
import io.linearmc.layout.Layout
import io.linearmc.layout.LayoutReader
import io.linearmc.layout.RegionImage
import io.linearmc.layout.SwapReader
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory

/**
 * One Linear region in memory. It opens every layout and writes only V3, to a `.linear` file.
 * Opening and reading never change a file: an old layout is rewritten by the first flush that has a change to save.
 */
class LinearRegion private constructor(path: Path, level: Int, image: RegionImage) : RegionStore {
	private val level = if (level in 1..22) level else LEVEL
	private val layout = image.layout
	private val damaged = image.broken != null || image.damaged
	private val old = layout != Layout.V2 && layout != Layout.V3
	private val reportLock = Any()
	@Volatile private var reported = -1 // the last turn in which the marker was told
	private val flushLock = Any() // taken before the other two, never after them
	private val slotLock = Any() // guards every field below

	// Buckets per side. A V2 or V3 file keeps its own, so its frames can be reused.
	private val grid = if (old) GRID else image.grid

	// What the file has on disk, one zstd frame per bucket. Changed only by a flush, which takes out the ones it is about to replace.
	private var frames = if (old) arrayOfNulls(GRID * GRID) else image.frames
	private var hashes = if (old) LongArray(GRID * GRID) else image.hashes
	private val slots = image.chunks
	private val times = image.times

	// Buckets whose chunks are all in slots.
	private val loaded = BooleanArray(grid * grid) { frames[it] == null }
	private val used = LongArray(grid * grid).also { it.fill(System.nanoTime()) } // when each one was last read or written

	// Chunks written while their bucket was closed. The older copy in the frame must not replace them.
	private val owned = BooleanArray(1024)
	private val dirty = BooleanArray(grid * grid)
	private var changes = 0 // how many buckets are dirty
	private var turn = 0 // how many flushes took changes
	private var saving = false // a flush has taken changes that are not on disk yet
	private val lost = image.lost
	private var stale = old // the frames do not have the content yet, so the next flush writes every bucket
	private var closed = false
	private var known = files(path).any(Files::exists) // the region has a file, so a missing one was moved

	/** The file of this region. It changes when a B_LINEAR region becomes a `.linear` file. */
	@Volatile
	var path: Path = path
		private set

	@Throws(IOException::class)
	constructor(path: Path, level: Int) : this(path, level, open(path))

	/** Also works after [close], for a reader that got the region just before. */
	@Throws(IOException::class)
	override fun read(key: Long): DataInputStream? {
		val chunk = chunk(ChunkKey.index(key)) ?: return null
		return DataInputStream(ByteArrayInputStream(chunk.unpack()))
	}

	@Throws(IOException::class)
	override fun has(key: Long): Boolean = chunk(ChunkKey.index(key)) != null

	/** Time of the last write of the chunk, in seconds. */
	@Throws(IOException::class)
	fun seconds(key: Long): Int {
		val index = ChunkKey.index(key)
		return loaded(index) { times[index] }
	}

	@Throws(IOException::class)
	override fun write(key: Long, data: ByteBuffer) = store(key, if (data.hasRemaining()) ChunkBuffer.pack(data) else null, now())

	@Throws(IOException::class)
	fun put(key: Long, chunk: Packed) = put(key, chunk, now())

	/** Stores a chunk with the time of its last write. */
	@Throws(IOException::class)
	fun put(key: Long, chunk: Packed, seconds: Int) = store(key, if (chunk.size == 0) null else chunk, seconds)

	private fun store(key: Long, chunk: Packed?, seconds: Int) {
		val index = ChunkKey.index(key)
		val bucket = bucket(index)
		val turn = synchronized(slotLock) {
			if (closed) throw IOException("Region $path is closed, chunk ${ChunkKey.text(key)} was not saved")
			slots[index] = chunk
			times[index] = seconds
			lost[index] = false
			if (!loaded[bucket]) owned[index] = true
			used[bucket] = System.nanoTime()
			mark(bucket)
			turn
		}
		report(turn)
	}

	// Marks a bucket for the next flush. Needs slotLock.
	private fun mark(bucket: Int) {
		if (dirty[bucket]) return
		dirty[bucket] = true
		changes++
	}

	// Tells the marker once per turn. Others wait for the first one: a write that returned before that would be missed by a forced flush.
	private fun report(turn: Int) {
		if (reported >= turn) return
		synchronized(reportLock) {
			if (reported >= turn) return
			marker.mark(this)
			reported = turn
		}
	}

	internal fun chunk(index: Int): Packed? = loaded(index) {
		val chunk = slots[index]
		// A time without a chunk means that it was deleted after the damage. An empty bucket has no times, so there it stays damaged.
		if (chunk == null && lost[index] && times[index] == 0) throw IOException("Chunk ${ChunkKey.text(ChunkKey.of(index and 31, index shr 5))} of $path is damaged")
		chunk
	}

	// Runs read under slotLock once slots has the chunk, which may take opening its bucket.
	private inline fun <T> loaded(index: Int, read: () -> T): T {
		val bucket = bucket(index)
		while (true) {
			synchronized(slotLock) {
				if (loaded[bucket] || owned[index]) {
					used[bucket] = System.nanoTime()
					return read()
				}
			}
			expand(bucket)
		}
	}

	// Two threads may open the same bucket at once. Both get the same chunks, and the second result is dropped.
	private fun expand(b: Int) {
		val frame = synchronized(slotLock) { if (loaded[b]) return else frames[b]!! }
		val bucket = try {
			BucketCodec.decode(frame, BucketLayout.V3, grid)
		} catch (e: IOException) {
			throw keep(path, IOException("Cannot open bucket $b of $path: ${e.message}", e))
		}
		synchronized(slotLock) {
			if (loaded[b] || frames[b] !== frame) return // the bucket may even have been opened, saved and trimmed since
			for (slot in bucket.times.indices) {
				val index = BucketLayout.V3.index(grid, b, slot)
				if (owned[index]) continue
				slots[index] = bucket.chunks[slot]
				times[index] = bucket.times[slot]
			}
			loaded[b] = true
			used[b] = System.nanoTime()
		}
		folder(path).watch(this)
	}

	// Drops the chunks of buckets that the file has and nobody used for a while. Returns whether it left some that can go later.
	internal fun trim(idle: Long = IDLE): Boolean = synchronized(slotLock) {
		val now = System.nanoTime()
		var left = false
		for (b in loaded.indices) {
			if (!loaded[b] || dirty[b] || frames[b] == null) continue
			if (now - used[b] < idle) {
				left = true
				continue
			}
			for (slot in 0 until 1024 / loaded.size) {
				val index = BucketLayout.V3.index(grid, b, slot)
				slots[index] = null
				owned[index] = false
			}
			loaded[b] = false
		}
		left
	}

	private fun bucket(index: Int): Int {
		val side = 32 / grid
		return (index and 31) / side * grid + (index shr 5) / side
	}

	override fun isDirty(): Boolean = synchronized(slotLock) { changes > 0 || saving }

	override fun settle() = synchronized(flushLock) {}

	@Throws(IOException::class)
	override fun flush() {
		synchronized(flushLock) {
			val content = take() ?: return
			val start = System.nanoTime()
			try {
				val stored = save(content)
				val raw = content.sumOf { bucket -> bucket?.chunks?.sumOf { it?.size?.toLong() ?: 0L } ?: 0L }
				folder(path).stats.saved((System.nanoTime() - start) / 1000, raw, stored)
			} catch (e: Throwable) {
				val turn = synchronized(slotLock) {
					saving = false
					for (b in content.indices) if (content[b] != null) mark(b)
					turn
				}
				report(turn)
				throw e
			}
			if (trim()) folder(path).watch(this)
		}
	}

	/** Writes the file of a region that has none yet, so that a search for the region finds it before the first flush. */
	@Throws(IOException::class)
	fun create(): Unit = synchronized(flushLock) {
		if (known) return
		Files.createDirectories(path.toAbsolutePath().parent)
		SafeFiles.replace(path) { BucketLayout.write(it, grid, frames, hashes) }
		known = true
	}

	/** Saves the region and drops its unpacked chunks. Unlike after [close], it can still be used. */
	@Throws(IOException::class)
	fun rest() {
		flush()
		trim(0)
	}

	/** Saves the region and refuses later writes. If that fails the region stays open and dirty, so nothing is lost. */
	@Throws(IOException::class)
	override fun close() {
		synchronized(slotLock) { closed = true }
		try {
			flush()
		} catch (e: Throwable) {
			synchronized(slotLock) { closed = false }
			throw e
		}
		FolderFlush.forget(path.toAbsolutePath().parent, this)
	}

	// Writes the region even though it has no change. If that fails nothing tries again, because the server may have a newer region by then.
	internal fun rewrite() {
		synchronized(slotLock) { mark(0) }
		try {
			flush()
		} finally {
			FolderFlush.forget(path.toAbsolutePath().parent, this)
		}
	}

	// Takes the chunks of every bucket to write and marks the region clean. Returns null when nothing changed.
	private fun take(): Array<Bucket?>? {
		while (true) {
			val closed = synchronized(slotLock) {
				if (changes == 0) return null
				val closed = dirty.indices.firstOrNull { dirty[it] && !loaded[it] }
				if (closed == null) return snapshot()
				closed
			}
			try {
				expand(closed)
			} catch (_: IOException) {
				// The frame is intact but its content is not. New chunks must still be saved, so the old bytes go aside first.
				SafeFiles.preserve(path, Aside.CONFLICT)
				synchronized(slotLock) { loaded[closed] = true }
			}
		}
	}

	private fun snapshot(): Array<Bucket?> {
		val content = Array(dirty.size) { b ->
			if (!dirty[b] && !stale) return@Array null
			val bucket = Bucket(1024 / dirty.size)
			for (slot in bucket.times.indices) {
				val index = BucketLayout.V3.index(grid, b, slot)
				bucket.chunks[slot] = slots[index]
				bucket.times[slot] = times[index]
			}
			bucket
		}
		// While the new frame is not on disk only slots has the changes, so trim must not touch the bucket.
		for (b in dirty.indices) if (dirty[b]) frames[b] = null
		dirty.fill(false)
		changes = 0
		saving = true
		turn++
		return content
	}

	// Returns the size of the new frames.
	private fun save(content: Array<Bucket?>): Long {
		var stored = 0L
		val newFrames = frames.clone()
		val newHashes = hashes.clone()
		for (b in content.indices) {
			val frame = BucketCodec.encode(content[b] ?: continue, level)
			newFrames[b] = frame
			newHashes[b] = if (frame == null) 0 else BucketCodec.hash(frame)
			stored += frame?.size ?: 0
		}
		val from = path
		// A conversion can replace the file of an open region. Its new file has the same chunks, except the ones to write now.
		val moved = known && files(from).none(Files::exists)
		val mca = from.resolveSibling("${from.fileName}".substringBeforeLast('.') + Format.ANVIL.extension)
		if (moved && Files.exists(mca)) merge(mca, content)
		else if (newFrames.any { it != null } || Files.exists(from)) {
			if (stale && layout == Layout.PUMPKIN && !moved) SafeFiles.preserve(from, Aside.PUMPKIN)
			val target = linear(from)
			if (target != from && !moved && Files.exists(target)) throw FileAlreadyExistsException("$target")
			Files.createDirectories(target.toAbsolutePath().parent)
			SafeFiles.replace(target, { tmp ->
				Regions.locked {
					if (known && !moved) check(files(from)) // or the old file would come back beside the new one
					SafeFiles.rename(tmp, target)
				}
				SafeFiles.sync(target.toAbsolutePath().parent)
			}) { BucketLayout.write(it, grid, newFrames, newHashes) }
			if (moved) path = target else if (target != from) leave(from, target, content)
			known = true
		}
		synchronized(slotLock) {
			frames = newFrames
			hashes = newHashes
			stale = false
			saving = false
		}
		return stored
	}

	private fun merge(mca: Path, content: Array<Bucket?>) {
		val file = Regions.locked {
			check(listOf(mca)) // opening would create it
			Regions.anvil.open(mca, mca.toAbsolutePath().parent)
		}
		file.use { store ->
			for (b in content.indices) content[b]?.chunks?.forEachIndexed { slot, chunk ->
				val key = ChunkKey.of(mca, BucketLayout.V3.index(grid, b, slot))
				if (chunk != null) store.write(key, ByteBuffer.wrap(Envelope.plain(chunk))) else if (store.has(key)) store.write(key, ByteBuffer.allocate(0))
			}
			store.flush()
		}
		SafeFiles.force(mca)
	}

	// Throws when a conversion deleted the files that this save began with. The next save finds the new one.
	private fun check(files: List<Path>) {
		if (files.none(Files::exists)) throw IOException("${files[0]} was converted during this save")
	}

	// Moves on from B_LINEAR. The old files go only after the new one was read back and has the same chunks.
	private fun leave(from: Path, target: Path, content: Array<Bucket?>) {
		val chunks = arrayOfNulls<Packed>(1024)
		for (b in content.indices) content[b]!!.chunks.forEachIndexed { slot, chunk -> chunks[BucketLayout.V3.index(grid, b, slot)] = chunk }
		try {
			if (!holds(target, chunks)) throw IOException("$target differs from what was written to it")
		} catch (e: Throwable) {
			Files.deleteIfExists(target)
			throw e
		}
		path = target
		try {
			if (damaged) LOG.warn("{} or its .swp is damaged. Both stay beside {}, which replaces them. Damaged chunks cannot be read until you delete the old files.", from, target.fileName) else discard(from)
		} catch (e: IOException) {
			LOG.warn("Cannot delete {}, which {} replaced", from, target.fileName, e)
		}
	}

	// Called when a region has changes that the last flush did not take, or could not save.
	internal fun interface Marker {
		fun mark(region: LinearRegion)
	}

	internal companion object {
		const val LEVEL = 6
		const val GRID = 8
		private const val BUFFERED = ".b_linear"
		private val IDLE = TimeUnit.SECONDS.toNanos(10) // long enough that opening the bucket again does not matter
		private val LOG = LoggerFactory.getLogger("LinearMC")
		val TRACK = Marker { folder(it.path).mark(it) }

		// Tests replace it to count the calls, or to keep the background flush away from their files.
		@Volatile var marker = TRACK

		private fun folder(path: Path) = FolderFlush.of(path.toAbsolutePath().parent)

		private fun now() = (System.currentTimeMillis() / 1000).toInt()

		private fun open(path: Path): RegionImage {
			SafeFiles.quarantine(path)
			val buffered = "$path".endsWith(BUFFERED)
			val image = try {
				if (buffered) SwapReader.read(path) else LayoutReader.read(path)
			} catch (_: NoSuchFileException) {
				null
			} catch (e: IOException) {
				throw keep(path, e)
			}
			image?.broken?.let { keep(path, it) }
			if (buffered) return image ?: RegionImage(Layout.B_LINEAR, 0)
			return (image ?: RegionImage(Layout.V3, GRID)).also { recall(path, it) }
		}

		// Marks the chunks that were already damaged when the region moved on from B_LINEAR. Its swap stays beside the new file.
		private fun recall(path: Path, image: RegionImage) {
			val (old, swap) = files(path.resolveSibling("${path.fileName}".removeSuffix(".linear") + BUFFERED))
			if (!Files.exists(swap)) return
			try {
				SwapReader.read(old)?.lost?.copyInto(image.lost)
			} catch (e: SwapReader.Unusable) {
				LOG.warn("Ignoring {}, which {} replaced: {}", old, path.fileName, e.message)
			}
		}

		// Copies a file that cannot be read aside, before the server generates its chunks again.
		private fun keep(path: Path, cause: IOException): IOException {
			for (file in files(path)) try {
				if (!Files.exists(file)) continue
				LOG.error("{} cannot be read ({}). Its bytes were copied to {}", file, cause.message, SafeFiles.preserve(file, Aside.CONFLICT))
				folder(path).stats.conflict()
			} catch (e: IOException) {
				LOG.error("{} cannot be read and cannot be copied aside", file, e)
			}
			return cause
		}

		private fun files(path: Path) = if ("$path".endsWith(BUFFERED)) listOf(path, path.resolveSibling("${path.fileName}.swp")) else listOf(path)

		fun linear(path: Path): Path = path.resolveSibling("${path.fileName}".removeSuffix(BUFFERED).removeSuffix(".linear") + ".linear")

		// Whether the region at path has all of these chunks with the same content.
		fun holds(path: Path, chunks: Array<Packed?>): Boolean {
			LinearRegion(path, LEVEL, LayoutReader.read(path)).use { region ->
				for (index in chunks.indices) {
					val chunk = chunks[index] ?: continue
					val other = region.chunk(index) ?: return false
					if (!chunk.same(other)) return false
				}
			}
			return true
		}

		// Deletes the files of a region that another file replaced.
		fun discard(from: Path) {
			for (file in files(from)) Files.deleteIfExists(file)
			SafeFiles.sync(from.toAbsolutePath().parent)
		}
	}
}
