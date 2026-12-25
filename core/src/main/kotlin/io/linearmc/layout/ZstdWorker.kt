package io.linearmc.layout

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdCompressCtx
import com.github.luben.zstd.ZstdDecompressCtx
import com.github.luben.zstd.ZstdException
import io.linearmc.region.Packed
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedDeque

// Reusable zstd contexts and buffers for one thread at a time.
// They are pooled, not thread-local: zstd-jni frees a context only on close, so a thread that ends would leak its own.
internal class ZstdWorker private constructor() {
	private val encoder = ZstdCompressCtx().setChecksum(true)
	private val decoder = ZstdDecompressCtx()
	private var out = EMPTY

	// Uncompressed bytes: the result of inflate and the input of deflate.
	var raw = EMPTY
		private set

	// Returns raw with at least size bytes. Its content is lost when it has to grow.
	fun room(size: Int): ByteArray {
		if (raw.size < size) {
			raw = EMPTY // lets the old buffer go before the new one is allocated
			raw = ByteArray(maxOf(size, START))
		}
		return raw
	}

	// Reads size bytes into raw. The size comes from a file that may be damaged, so memory is only taken as the data arrives.
	fun fill(input: InputStream, size: Int): ByteArray {
		room(minOf(size, KEEP))
		var length = 0
		while (length < size) {
			if (length == raw.size) raw = raw.copyOf(minOf(raw.size * 2L, size.toLong()).toInt())
			val count = input.read(raw, length, minOf(raw.size, size) - length)
			if (count < 0) throw EOFException("Truncated: $length of $size bytes")
			length += count
		}
		return raw
	}

	// Decompresses frame into raw and returns the length. The size a frame declares is only a hint, and many declare none.
	fun inflate(frame: ByteArray, limit: Int = MAX_FILE): Int {
		val declared = Zstd.getFrameContentSize(frame)
		if (declared > limit) throw IOException("zstd frame is over $limit bytes")
		// A size far beyond what chunks compress to is not believed at first: the frame may be damaged.
		room(if (declared > 0) minOf(declared, maxOf(frame.size * 64L, KEEP.toLong())).toInt() else minOf(frame.size * 4L, limit.toLong()).toInt())
		while (true) {
			try {
				return decoder.decompressByteArray(raw, 0, minOf(raw.size, limit), frame, 0, frame.size)
			} catch (e: ZstdException) {
				if (e.errorCode != Zstd.errDstSizeTooSmall()) throw IOException("Damaged zstd frame: ${e.message}", e)
				if (raw.size >= limit) throw IOException("zstd frame is over $limit bytes", e)
				room(minOf(raw.size * 2L, limit.toLong()).toInt())
			}
		}
	}

	// Compresses the first size bytes of raw.
	fun deflate(size: Int, level: Int): ByteArray {
		val bound = Math.toIntExact(Zstd.compressBound(size.toLong()))
		if (out.size < bound) out = ByteArray(bound)
		val length = encoder.setLevel(level).compressByteArray(out, 0, bound, raw, 0, size)
		return out.copyOf(length)
	}

	fun pack(source: ByteArray, from: Int, length: Int): Packed {
		val bound = Packed.bound(length)
		if (out.size < bound) out = ByteArray(maxOf(bound, START))
		return Packed.of(source, from, length, out)
	}

	private fun trim() {
		if (raw.size > KEEP) raw = EMPTY
		if (out.size > KEEP) out = EMPTY
	}

	companion object {
		private const val START = 64 * 1024
		private const val KEEP = 4 * 1024 * 1024
		private val EMPTY = ByteArray(0)
		private val idle = ConcurrentLinkedDeque<ZstdWorker>()

		inline fun <T> use(block: (ZstdWorker) -> T): T {
			val worker = idle.pollFirst() ?: ZstdWorker()
			try {
				return block(worker)
			} finally {
				worker.trim()
				idle.addFirst(worker)
			}
		}
	}
}
