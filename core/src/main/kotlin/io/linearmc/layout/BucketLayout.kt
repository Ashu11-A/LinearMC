package io.linearmc.layout

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.GatheringByteChannel

// Header and bucket table of the layouts that compress chunks in buckets.
// A file is a header, a table with one entry per bucket, one zstd frame per bucket that has chunks, and the magic again.
internal class BucketLayout private constructor(
	private val layout: Layout,
	// How much the stored length of a chunk exceeds its payload.
	val extra: Int,
	// Buckets, and the chunks inside each one, run along x first instead of z.
	private val rows: Boolean,
	// Has time, region position, bitmap and features in the header, and a level byte per table entry.
	private val full: Boolean,
	// Refuses a region position that differs from the file name, and caps times that do not fit.
	private val strict: Boolean,
) {
	private val entry = if (full) 13 else 12

	// Index, x + z * 32, of the chunk at position slot of bucket.
	fun index(grid: Int, bucket: Int, slot: Int): Int {
		val side = 32 / grid
		val outer = bucket / grid * side + slot / side
		val inner = bucket % grid * side + slot % side
		return if (rows) outer * 32 + inner else inner * 32 + outer
	}

	fun seconds(time: Long): Int = if (strict && time ushr 31 != 0L) Int.MAX_VALUE else time.toInt()

	// Validates file down to the hash of every frame, without decompressing any.
	fun open(file: ByteArray, x: Int, z: Int): RegionImage {
		val input = ByteBuffer.wrap(file).position(9)
		need(input, if (full) 146 else 1)
		if (full) input.getLong() // newest time, only informative
		val grid = input.get().toInt()
		if (grid !in 1..32 || grid.countOneBits() != 1) fail("invalid grid $grid")
		if (full) {
			val fileX = input.getInt()
			val fileZ = input.getInt()
			if (strict && (fileX != x || fileZ != z)) fail("is region $fileX, $fileZ but the file name says $x, $z")
			input.position(input.position() + 128) // the presence bitmap has no hash, so it is never trusted
			skipFeatures(input)
		}
		val image = RegionImage(layout, grid)
		need(input, image.frames.size * entry + 8)
		val sizes = IntArray(image.frames.size)
		var total = 0L
		for (i in sizes.indices) {
			sizes[i] = input.getInt()
			if (full) input.get()
			image.hashes[i] = input.getLong()
			if (sizes[i] < 0) fail("invalid size of bucket $i")
			total += sizes[i]
		}
		if (input.remaining() - 8L != total) fail("frames take ${input.remaining() - 8} bytes, expected $total")
		if (input.getLong(file.size - 8) != MAGIC) fail("invalid footer")
		var at = input.position()
		for (i in sizes.indices) {
			val hash = if (sizes[i] == 0) 0L else BucketCodec.hash(file, at, sizes[i])
			if (hash != image.hashes[i]) fail("hash mismatch in bucket $i")
			if (sizes[i] > 0) image.frames[i] = file.copyOfRange(at, at + sizes[i])
			at += sizes[i]
		}
		return image
	}

	private fun skipFeatures(input: ByteBuffer) {
		var entries = 0
		var bytes = 0
		while (true) {
			need(input, 1)
			val name = input.get().toInt() and 0xFF
			if (name == 0) return
			need(input, name + 4)
			input.position(input.position() + name + 4)
			bytes += name + 4
			if (++entries > 64 || bytes > 4096) fail("too many features")
		}
	}

	private fun need(input: ByteBuffer, bytes: Int) {
		if (input.remaining() < bytes) fail("truncated")
	}

	private fun fail(reason: String): Nothing = throw IOException("$layout: $reason")

	companion object {
		@JvmField val V2 = BucketLayout(Layout.V2, extra = 8, rows = false, full = true, strict = false)
		@JvmField val V3 = BucketLayout(Layout.V3, extra = 8, rows = false, full = false, strict = false)
		@JvmField val PUMPKIN = BucketLayout(Layout.PUMPKIN, extra = 0, rows = true, full = true, strict = true)

		// Writes a V3 region. A frame that did not change, from V2 or V3, goes back as it is.
		fun write(channel: GatheringByteChannel, grid: Int, frames: Array<ByteArray?>, hashes: LongArray) {
			val head = ByteBuffer.allocate(10 + frames.size * V3.entry)
			head.putLong(MAGIC).put(4).put(grid.toByte())
			val parts = ArrayList<ByteBuffer>(frames.size + 2)
			parts.add(head)
			var left = head.capacity() + 8L
			for (i in frames.indices) {
				val frame = frames[i]
				head.putInt(frame?.size ?: 0).putLong(if (frame == null) 0 else hashes[i])
				if (frame == null) continue
				parts.add(ByteBuffer.wrap(frame))
				left += frame.size
			}
			head.flip()
			parts.add(ByteBuffer.allocate(8).putLong(MAGIC).flip())
			if (left > MAX_FILE) throw IOException("Region has $left bytes, the limit is $MAX_FILE")
			val buffers = parts.toTypedArray()
			while (left > 0) left -= channel.write(buffers)
		}
	}
}
