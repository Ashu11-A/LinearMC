package io.linearmc.layout

import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import io.linearmc.region.Packed
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import net.jpountz.lz4.LZ4Exception
import net.jpountz.lz4.LZ4Factory
import net.jpountz.xxhash.XXHashFactory
import org.slf4j.LoggerFactory

// Reads B_LINEAR: a `.b_linear` master and the `.b_linear.swp` that a crash leaves beside it. Neither file is changed.
// A swap chunk counts only when its LZ4 block and its hash are valid, and it wins over the master unless the master has a newer one.
internal object SwapReader {
	private const val MASTER_MAGIC = -0x200812250269L
	private const val SWAP_MAGIC = 0x1145141919810L
	private const val VERSION: Byte = 2
	private const val SEED = 0x0721
	private const val MASTER_HEADER = 18
	private const val SWAP_HEADER = 21 + 1024 * 17
	private const val ENVELOPE = 16 // length, time in milliseconds, hash
	private val LOG = LoggerFactory.getLogger(SwapReader::class.java)
	private val LZ4 = LZ4Factory.fastestInstance().safeDecompressor()
	private val HASH = XXHashFactory.fastestInstance().hash32()

	// Chunks of one of the two files.
	private class Copy {
		val chunks = arrayOfNulls<Packed>(1024)
		val millis = LongArray(1024)
		val hashes = IntArray(1024)
		val offsets = LongArray(1024) // only of a swap
		val damaged = BooleanArray(1024)
	}

	// Returns null when there is no master and the swap has no valid chunk.
	// Throws Unusable when the master is unreadable and the swap cannot replace it.
	fun read(path: Path): RegionImage? = openSwap(path.resolveSibling("${path.fileName}.swp")).use { channel ->
		val header = if (channel == null) null else readHeader(channel, path)
		val seed = header?.getInt(9) ?: SEED
		val image = RegionImage(Layout.B_LINEAR, 0)
		val master = try {
			readMaster(path, seed)
		} catch (e: BrokenMaster) {
			image.broken = e
			null
		}
		val swap = if (header == null) Copy() else readSwap(channel!!, header, seed)
		image.damaged = channel != null && header == null
		merge(image, master ?: Copy(), swap, path)
		if (master == null && swap.chunks.all { it == null }) {
			val cause = image.broken ?: return null
			throw Unusable("Cannot read $path: ${cause.message}, and its swap has no valid chunk", cause)
		}
		image
	}

	// Whether the swap of path has a header that can be read, so its chunks count.
	fun hasHeader(path: Path): Boolean = openSwap(path.resolveSibling("${path.fileName}.swp")).use { it != null && readHeader(it, path) != null }

	private fun merge(image: RegionImage, master: Copy, swap: Copy, path: Path) {
		for (i in 0 until 1024) {
			val newer = swap.chunks[i] != null && (master.chunks[i] == null || swap.millis[i] >= master.millis[i])
			val damaged = swap.damaged[i] || newer && misplaced(i, master, swap)
			val from = if (newer && !damaged) swap else master
			image.chunks[i] = from.chunks[i]
			image.times[i] = (from.millis[i] / 1000).toInt()
			if (!damaged) continue
			image.damaged = true
			image.lost[i] = master.chunks[i] == null
			LOG.warn("Chunk {} in the swap of {} is damaged, copy in the master: {}", i, path, master.chunks[i] != null)
		}
	}

	// Up to 1.4.0, a crash while the swap was being compacted could leave the chunk of another position at i.
	// It is the one the master has there. Two chunks that are really equal have a sector each.
	private fun misplaced(i: Int, master: Copy, swap: Copy): Boolean =
		!same(swap, i, master, i) && (0 until 1024).any { same(swap, i, master, it) && (swap.offsets[it] == swap.offsets[i] || !same(swap, i, swap, it)) }

	private fun same(a: Copy, i: Int, b: Copy, j: Int): Boolean =
		a.hashes[i] == b.hashes[j] && a.millis[i] == b.millis[j] && b.chunks[j] != null && a.chunks[i]!!.same(b.chunks[j]!!)

	// The content is bad, as opposed to a disk that failed to read it.
	private class BrokenMaster(reason: String, cause: Throwable? = null) : IOException(reason, cause)
	class Unusable(reason: String, cause: Throwable) : IOException(reason, cause)

	private fun readMaster(path: Path, seed: Int): Copy? {
		val file = try {
			if (Files.size(path) > MAX_FILE) throw BrokenMaster("over $MAX_FILE bytes")
			Files.readAllBytes(path)
		} catch (_: NoSuchFileException) {
			return null
		}
		val header = ByteBuffer.wrap(file)
		if (file.size < MASTER_HEADER || header.getLong() != MASTER_MAGIC || header.get() != VERSION) throw BrokenMaster("invalid header")
		val copy = Copy()
		try {
			val body = ByteArrayInputStream(file, MASTER_HEADER, file.size - MASTER_HEADER)
			DataInputStream(ZstdInputStreamNoFinalizer(body)).use { input ->
				ZstdWorker.use { worker ->
					for (i in 0 until 1024) {
						val length = input.readInt()
						if (length == 0) continue
						if (length !in ENVELOPE..MAX_CHUNK + ENVELOPE) throw IOException("invalid length $length of chunk $i")
						input.readFully(worker.room(length), 0, length)
						// A master at rest always has the default seed; only one left by a crash can have the seed of its swap.
						if (!store(copy, i, worker, length, SEED) && !store(copy, i, worker, length, seed)) throw IOException("hash mismatch in chunk $i")
					}
				}
				if (input.read() != -1) throw IOException("trailing bytes")
			}
		} catch (e: IOException) {
			throw BrokenMaster(e.message ?: "truncated", e)
		}
		return copy
	}

	private fun openSwap(path: Path): FileChannel? = try {
		FileChannel.open(path)
	} catch (_: NoSuchFileException) {
		null
	}

	private fun readHeader(swap: FileChannel, path: Path): ByteBuffer? {
		val header = if (swap.size() < SWAP_HEADER) null else read(swap, 0, SWAP_HEADER)
		if (header != null && header.getLong(0) == SWAP_MAGIC && header.get(8) == VERSION) return header
		LOG.warn("Ignoring the unreadable swap of {}", path)
		return null
	}

	private fun readSwap(swap: FileChannel, header: ByteBuffer, seed: Int): Copy = ZstdWorker.use { worker ->
		val copy = Copy()
		for (i in 0 until 1024) {
			val entry = 21 + i * 17
			// Not live means deleted or never saved. The swap cannot tell which, so the master copy stays.
			if (header.get(entry + 16) != 1.toByte()) continue
			copy.offsets[i] = header.getLong(entry)
			val length = unpack(worker, swap, copy.offsets[i], header.getLong(entry + 8))
			copy.damaged[i] = length <= ENVELOPE || !store(copy, i, worker, length, seed)
		}
		copy
	}

	// Unpacks a sector, an LZ4 block after its unpacked length, and returns that length, or 0 when the sector is damaged.
	private fun unpack(worker: ZstdWorker, swap: FileChannel, at: Long, size: Long): Int {
		if (at < SWAP_HEADER || size !in 5..MAX_CHUNK + 1024L || at > swap.size() - size) return 0
		val sector = read(swap, at, size.toInt()).array()
		val length = ByteBuffer.wrap(sector).getInt()
		if (length !in ENVELOPE..MAX_CHUNK + ENVELOPE || length > size * 255) return 0 // LZ4 cannot shrink further
		return try {
			if (LZ4.decompress(sector, 4, sector.size - 4, worker.room(length), 0, length) == length) length else 0
		} catch (_: LZ4Exception) {
			0
		}
	}

	// Verifies the envelope at the start of the worker's buffer and keeps its chunk. An empty payload is valid and means no chunk.
	private fun store(copy: Copy, index: Int, worker: ZstdWorker, length: Int, seed: Int): Boolean {
		val envelope = ByteBuffer.wrap(worker.raw)
		val size = length - ENVELOPE
		if (envelope.getInt(0) != size || HASH.hash(worker.raw, ENVELOPE, size, seed) != envelope.getInt(12)) return false
		if (size == 0) return true
		copy.chunks[index] = worker.pack(worker.raw, ENVELOPE, size)
		copy.millis[index] = envelope.getLong(4)
		copy.hashes[index] = envelope.getInt(12)
		return true
	}

	private fun read(channel: FileChannel, from: Long, size: Int): ByteBuffer {
		val target = ByteBuffer.allocate(size)
		while (target.hasRemaining()) if (channel.read(target, from + target.position()) < 0) throw EOFException()
		return target.flip()
	}
}
