package io.linearmc.region

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

/** One open region file. Chunks are addressed with [ChunkKey]. */
interface RegionStore : AutoCloseable {
	/** Returns the chunk, or null when it is absent. */
	@Throws(IOException::class)
	fun read(key: Long): DataInputStream?

	/** Stores the remaining bytes of [data] without moving its position. No bytes means delete. */
	@Throws(IOException::class)
	fun write(key: Long, data: ByteBuffer)

	@Throws(IOException::class)
	fun has(key: Long): Boolean

	/** Returns when every write accepted before the call is on disk. */
	@Throws(IOException::class)
	fun flush()

	@Throws(IOException::class)
	override fun close()

	/** Whether some change is not on disk yet, also while a flush is writing it. */
	fun isDirty(): Boolean

	/** Waits for a flush that another thread is running. */
	fun settle() {}
}
