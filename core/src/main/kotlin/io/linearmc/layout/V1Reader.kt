package io.linearmc.layout

import com.github.luben.zstd.ZstdInputStreamNoFinalizer
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

// V1: one zstd frame with a table of 1024 sizes and times, then every payload in index order.
internal object V1Reader {
	private const val HEADER = 32
	private const val FOOTER = 8

	// Says why file is not V1, or returns null when header, length and footer agree.
	fun flaw(file: ByteArray): String? =
		if (file.size < HEADER + FOOTER) "truncated" else flaw(file, file.size.toLong(), ByteBuffer.wrap(file).getLong(file.size - FOOTER))

	// The same for a file of which only the start and the last 8 bytes were read.
	fun flaw(start: ByteArray, size: Long, footer: Long): String? {
		val input = ByteBuffer.wrap(start)
		val count = input.getShort(18).toInt() and 0xFFFF
		val packed = Integer.toUnsignedLong(input.getInt(20))
		return when {
			count > 1024 -> "invalid chunk count $count"
			packed != size - HEADER - FOOTER -> "invalid length $packed"
			footer != MAGIC -> "invalid footer"
			else -> null
		}
	}

	fun read(file: ByteArray): RegionImage {
		flaw(file)?.let { throw IOException("V1: $it") }
		val image = RegionImage(Layout.V1, 0)
		val body = ByteArrayInputStream(file, HEADER, file.size - HEADER - FOOTER)
		DataInputStream(ZstdInputStreamNoFinalizer(body)).use { input ->
			val table = ByteBuffer.wrap(input.readNBytes(1024 * 8))
			if (table.capacity() != 1024 * 8) throw IOException("V1: truncated table")
			var total = 0L
			ZstdWorker.use { worker ->
				for (i in 0 until 1024) {
					val size = table.getInt()
					image.times[i] = table.getInt()
					total += size
					if (size !in 0..MAX_CHUNK || total > MAX_FILE) throw IOException("V1: invalid size $size of chunk $i")
					if (size == 0) continue
					val raw = worker.room(size)
					input.readFully(raw, 0, size)
					image.chunks[i] = worker.pack(raw, 0, size)
				}
			}
			if (input.read() != -1) throw IOException("V1: trailing bytes")
		}
		return image
	}
}
