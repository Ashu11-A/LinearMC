package io.linearmc.server

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData
import io.linearmc.flush.FolderFlush
import io.linearmc.region.ChunkBuffer
import io.linearmc.region.ChunkKey
import io.linearmc.region.Envelope
import io.linearmc.region.LinearRegion
import io.linearmc.region.Packed
import io.linearmc.region.RegionStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionFileStorage.RegionFileSizeException
import net.minecraft.world.level.chunk.storage.RegionStorageInfo

/**
 * What the server has in its cache for a Linear region. Several of these can have the same [region], see [HostFiles].
 * The server may call it with its monitor held, so nothing here waits for another thread that needs that monitor.
 */
class LinearFile internal constructor(@JvmField val region: LinearRegion, private val entry: HostFiles.Entry) : RegionFile(INFO, EMPTY, EMPTY.parent, false) {
	init {
		super.close() // the constructor of the server needs a file, and nothing else uses it
	}

	override fun getPath(): Path = region.path

	// Runs action on the region, or on the .mca file that the server uses in place of it since a conversion.
	private inline fun <T> use(crossinline action: (RegionStore) -> T): T {
		if (!entry.isConverted) try {
			return action(region)
		} catch (e: IOException) {
			if (!entry.wasConverted()) throw e
		}
		return entry.use { action(it) }
	}

	@Throws(IOException::class)
	override fun getChunkDataInputStream(pos: ChunkPos): DataInputStream? {
		val key = key(pos)
		return use { if (it is LinearRegion) plain(it.read(key)) else it.read(key) }
	}

	// Without the envelope that older versions stored.
	private fun plain(chunk: DataInputStream?): DataInputStream? {
		if (chunk == null) return null
		chunk.mark(1)
		val plain = chunk.read() == Tag.TAG_COMPOUND.toInt()
		chunk.reset()
		return if (plain) chunk else DataInputStream(ByteArrayInputStream(Envelope.serve(chunk.readAllBytes())))
	}

	/** True also for a damaged chunk: reading it fails, and the server must not take it for a missing one. */
	override fun hasChunk(pos: ChunkPos): Boolean = try {
		use { it.has(key(pos)) }
	} catch (_: IOException) {
		true
	}

	override fun doesChunkExist(pos: ChunkPos): Boolean = hasChunk(pos)

	/** Stores what the server wrote for an `.mca` file. [startWrite] does not need that detour. */
	@Throws(IOException::class)
	public override fun write(pos: ChunkPos, data: ByteBuffer) = store(pos, if (data.hasRemaining()) Envelope.unwrap(data) else data)

	@Throws(IOException::class)
	override fun clear(pos: ChunkPos) = store(pos, ByteBuffer.allocate(0))

	private fun store(pos: ChunkPos, chunk: ByteBuffer) = use { it.write(key(pos), chunk.duplicate()) }

	// Has its own buffer, because the caller may open several streams or close this one on another thread.
	override fun getChunkDataOutputStream(pos: ChunkPos): DataOutputStream {
		val buffer = ByteArrayOutputStream(64 * 1024)
		return Output(buffer) { store(pos, ByteBuffer.wrap(buffer.toByteArray())) }
	}

	// The server writes and closes the output before this thread starts another chunk.
	internal fun startWrite(tag: CompoundTag, pos: ChunkPos): WriteData {
		val buffer = ChunkBuffer.take()
		lateinit var chunk: Packed
		return WriteData(tag, WriteData.WriteResult.WRITE, Output(buffer) { chunk = buffer.pack() }) { current ->
			// The region may have left the cache and come back since, even as an .mca file. Packing the chunk for that one takes a while,
			// in which other threads could evict and close it, so it needs the lock too.
			val file = current as? LinearFile ?: takeIf { entry.isConverted }
			if (file != null) file.use { put(it, key(pos), chunk) } else put(AnvilStore(current), key(pos), chunk)
		}
	}

	private fun put(file: RegionStore, key: Long, chunk: Packed) = if (file is LinearRegion) file.put(key, chunk) else file.write(key, ByteBuffer.wrap(chunk.unpack()))

	// Collects the NBT of a chunk. The first close hands it over.
	private inner class Output(private val buffer: ByteArrayOutputStream, private val store: () -> Unit) : DataOutputStream(buffer) {
		private var closed = false

		override fun close() {
			if (closed) return
			closed = true
			if (buffer.size() > MAX_CHUNK_SIZE) {
				FolderFlush.of(region.path.parent).stats.reject()
				throw RegionFileSizeException("Region file too large: ${buffer.size()}") // the server logs it and deletes the chunk
			}
			store()
		}
	}

	/** Does nothing. The server calls it after single chunks, and a flush of its storage saves every region through [FolderFlush]. */
	override fun flush() {}

	@Throws(IOException::class)
	override fun close() = HostFiles.close(region)

	private companion object {
		// Another type than "chunk", so that the server never tries to repair the header of the empty file.
		val INFO = RegionStorageInfo("linearmc", Level.OVERWORLD, "linear")
		val EMPTY: Path = Files.createTempFile("linearmc", ".mca").also { it.toFile().deleteOnExit() }

		fun key(pos: ChunkPos) = ChunkKey.of(pos.x(), pos.z())
	}
}
