package io.linearmc.region

import io.linearmc.layout.MAX_CHUNK
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import net.jpountz.lz4.LZ4Exception
import net.jpountz.lz4.LZ4Factory

/** One chunk as it is kept in memory: an LZ4 block and the [size] it unpacks to. */
class Packed internal constructor(@JvmField val lz4: ByteArray, @JvmField val size: Int) {
	// The target must have room for size bytes from that position on.
	internal fun unpack(target: ByteArray, at: Int) {
		val length = try {
			DECODER.decompress(lz4, 0, lz4.size, target, at, size)
		} catch (e: LZ4Exception) {
			throw IOException("Damaged LZ4 block", e)
		}
		if (length != size) throw IOException("LZ4 block has $length bytes, expected $size")
	}

	@Throws(IOException::class)
	fun unpack(): ByteArray = ByteArray(size).also { unpack(it, 0) }

	internal fun same(other: Packed): Boolean = size == other.size && (lz4.contentEquals(other.lz4) || unpack().contentEquals(other.unpack()))

	internal companion object {
		private val DECODER = LZ4Factory.fastestInstance().safeDecompressor()
		private val ENCODER = LZ4Factory.fastestInstance().fastCompressor()

		fun bound(length: Int): Int = ENCODER.maxCompressedLength(length)

		// Compresses through scratch, which needs bound(length) bytes. Only the exact result is allocated.
		fun of(source: ByteArray, from: Int, length: Int, scratch: ByteArray): Packed =
			Packed(scratch.copyOf(ENCODER.compress(source, from, length, scratch, 0, scratch.size)), length)
	}
}

/** Collects the bytes of one chunk and packs them. Each thread has one, which it reuses for every chunk. */
class ChunkBuffer private constructor() : ByteArrayOutputStream(START) {
	private var scratch = ByteArray(0)

	/** Whether the chunk is over the 500 MiB a region accepts. */
	fun isOversized(): Boolean = count > MAX_CHUNK

	@Throws(IOException::class)
	fun pack(): Packed = pack(buf, 0, count).also { clear() }

	// Also drops the array of a big chunk, so that a thread does not keep it.
	private fun clear() {
		if (buf.size > KEEP) buf = ByteArray(START)
		reset()
	}

	private fun pack(source: ByteArray, from: Int, length: Int): Packed {
		if (length > MAX_CHUNK) throw IOException("Chunk has $length bytes, the limit is $MAX_CHUNK")
		val bound = Packed.bound(length)
		if (scratch.size < bound) scratch = ByteArray(maxOf(bound, START))
		val chunk = Packed.of(source, from, length, scratch)
		if (scratch.size > KEEP) scratch = ByteArray(0)
		return chunk
	}

	companion object {
		private const val START = 64 * 1024
		private const val KEEP = 4 * 1024 * 1024
		private val BUFFERS = ThreadLocal.withInitial { ChunkBuffer() }

		/** The buffer of this thread, empty. */
		@JvmStatic
		fun take(): ChunkBuffer = BUFFERS.get().also { it.clear() }

		// Packs data without touching what the buffer of this thread holds.
		internal fun pack(data: ByteBuffer): Packed {
			val buffer = BUFFERS.get()
			if (data.hasArray()) return buffer.pack(data.array(), data.arrayOffset() + data.position(), data.remaining())
			if (data.remaining() > MAX_CHUNK) throw IOException("Chunk has ${data.remaining()} bytes, the limit is $MAX_CHUNK")
			val copy = ByteArray(data.remaining())
			data.duplicate().get(copy)
			return buffer.pack(copy, 0, copy.size)
		}
	}
}
