package io.linearmc.layout

import io.linearmc.region.Packed
import java.io.IOException
import java.nio.ByteBuffer
import net.openhft.hashing.LongHashFunction

// Chunks and times of one bucket, in the order the file stores them.
internal class Bucket(size: Int) {
	@JvmField val chunks = arrayOfNulls<Packed>(size)
	@JvmField val times = IntArray(size)
}

// Turns one zstd frame into the chunks of a bucket, and back.
internal object BucketCodec {
	private const val ENTRY = 12
	private val XX = LongHashFunction.xx()

	// The hash the bucket table keeps for a frame.
	fun hash(bytes: ByteArray, from: Int = 0, length: Int = bytes.size): Long = XX.hashBytes(bytes, from, length)

	fun decode(frame: ByteArray, layout: BucketLayout, grid: Int): Bucket = ZstdWorker.use { worker ->
		val bucket = Bucket(1024 / (grid * grid))
		val end = worker.inflate(frame)
		val raw = worker.raw
		val input = ByteBuffer.wrap(raw)
		var at = 0
		for (i in bucket.times.indices) {
			if (end - at < ENTRY) throw IOException("Truncated bucket")
			val stored = input.getInt(at)
			bucket.times[i] = layout.seconds(input.getLong(at + 4))
			at += ENTRY
			if (stored == 0) continue
			val length = stored - layout.extra
			if (length !in 1..MAX_CHUNK || length > end - at) throw IOException("Invalid chunk length $length")
			bucket.chunks[i] = worker.pack(raw, at, length)
			at += length
		}
		if (at != end) throw IOException("Trailing bytes in bucket")
		bucket
	}

	// Builds the V3 frame of bucket, or returns null when it has no chunks.
	fun encode(bucket: Bucket, level: Int): ByteArray? {
		var size = 0L
		for (chunk in bucket.chunks) if (chunk != null) size += chunk.size
		if (size == 0L) return null
		size += bucket.chunks.size * ENTRY
		if (size > MAX_FILE) throw IOException("Bucket has $size bytes, the limit is $MAX_FILE")
		return ZstdWorker.use { worker ->
			val raw = worker.room(size.toInt())
			val output = ByteBuffer.wrap(raw)
			for (i in bucket.chunks.indices) {
				val chunk = bucket.chunks[i]
				val stored = if (chunk == null) 0 else chunk.size + BucketLayout.V3.extra
				output.putInt(stored).putLong(Integer.toUnsignedLong(bucket.times[i]))
				if (chunk == null) continue
				chunk.unpack(raw, output.position())
				output.position(output.position() + chunk.size)
			}
			worker.deflate(size.toInt(), level)
		}
	}
}
