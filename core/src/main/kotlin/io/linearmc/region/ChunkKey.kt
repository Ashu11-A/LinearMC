package io.linearmc.region

import java.nio.file.Path

/** Chunk position in one long, x in the high half. */
object ChunkKey {
	@JvmStatic
	fun of(x: Int, z: Int): Long = (x.toLong() shl 32) or (z.toLong() and 0xFFFFFFFFL)

	// The chunk at index of the region that path is named after.
	internal fun of(path: Path, index: Int): Long {
		val (_, x, z) = "${path.fileName}".split('.')
		return of(x.toInt() * 32 + (index and 31), z.toInt() * 32 + (index shr 5))
	}

	@JvmStatic
	fun x(key: Long): Int = (key shr 32).toInt()

	@JvmStatic
	fun z(key: Long): Int = key.toInt()

	/** Position of the chunk inside its region, x + z * 32. */
	@JvmStatic
	fun index(key: Long): Int = (x(key) and 31) + (z(key) and 31) * 32

	@JvmStatic
	fun text(key: Long): String = "[${x(key)}, ${z(key)}]"
}
