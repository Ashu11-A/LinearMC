package io.linearmc.server

import io.linearmc.region.AnvilOpener
import io.linearmc.region.ChunkKey
import io.linearmc.region.RegionStore
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Path
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionStorageInfo

/** An `.mca` file that the core reads or writes with the code of the server. `Regions.setAnvil(AnvilStore)` makes the core use it. */
class AnvilStore(private val file: RegionFile) : RegionStore {
	@Throws(IOException::class)
	override fun read(key: Long): DataInputStream? = file.getChunkDataInputStream(pos(key))

	@Throws(IOException::class)
	override fun write(key: Long, data: ByteBuffer) {
		if (!data.hasRemaining()) return file.clear(pos(key))
		val bytes = ByteArray(data.remaining()).also { data.duplicate().get(it) }
		val output = file.getChunkDataOutputStream(pos(key))
		output.write(bytes)
		output.close() // stores the chunk, so it must not run after a failure
	}

	override fun has(key: Long): Boolean = file.hasChunk(pos(key))

	@Throws(IOException::class)
	override fun flush() = file.flush()

	@Throws(IOException::class)
	override fun close() = file.close()

	override fun isDirty() = false

	private fun pos(key: Long) = ChunkPos(ChunkKey.x(key), ChunkKey.z(key))

	companion object : AnvilOpener {
		@Throws(IOException::class)
		override fun open(path: Path, folder: Path): RegionStore {
			// With the type "chunk" the server may repair a broken header from the chunks, which only works where chunks are.
			val type = if ("${folder.fileName}" == "region") "chunk" else "linear"
			return AnvilStore(RegionFile(RegionStorageInfo("linearmc", Level.OVERWORLD, type), path, folder, false))
		}
	}
}
