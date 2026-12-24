package io.linearmc.convert

import io.linearmc.region.ChunkKey
import io.linearmc.region.RegionStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

// An .mca file as the code of the server writes it: 4 KiB sectors, the time of the write, and a chunk over 255 sectors in its own .mcc file.
internal class AnvilFile(path: Path, private val folder: Path) : RegionStore {
	private val file = RandomAccessFile(path.toFile(), "rw")

	override fun write(key: Long, data: ByteBuffer) {
		if (!data.hasRemaining()) {
			file.seek(ChunkKey.index(key) * 4L)
			return file.writeInt(0)
		}
		val body = ByteArrayOutputStream()
		DeflaterOutputStream(body).use { it.write(data.array(), data.arrayOffset() + data.position(), data.remaining()) }
		val big = body.size() + 5 > 255 * SECTOR
		if (big) Files.write(external(key), body.toByteArray())
		val at = maxOf(2, (file.length() + SECTOR - 1) / SECTOR)
		val length = if (big) 1 else body.size() + 1
		file.seek(at * SECTOR)
		file.writeInt(length)
		file.writeByte(if (big) 2 or 128 else 2)
		if (!big) file.write(body.toByteArray())
		val index = ChunkKey.index(key) * 4L
		file.seek(index)
		file.writeInt((at.toInt() shl 8) or (length + 4 + SECTOR - 1) / SECTOR)
		file.seek(SECTOR + index)
		file.writeInt((System.currentTimeMillis() / 1000).toInt())
	}

	// Null for a chunk with a wrong length or no .mcc file, like the server.
	override fun read(key: Long): DataInputStream? {
		file.seek(ChunkKey.index(key) * 4L)
		val at = file.readInt()
		if (at == 0) return null
		file.seek((at ushr 8).toLong() * SECTOR)
		val length = file.readInt()
		val kind = file.readUnsignedByte()
		if (length !in 1..(at and 255) * SECTOR) return null
		val body = if (kind < 128) ByteArray(length - 1).also(file::readFully) else external(key).let { if (Files.exists(it)) Files.readAllBytes(it) else return null }
		return DataInputStream(InflaterInputStream(ByteArrayInputStream(body)))
	}

	override fun has(key: Long) = read(key) != null

	private fun external(key: Long) = folder.resolve("c.${ChunkKey.x(key)}.${ChunkKey.z(key)}.mcc")

	override fun flush() {}

	override fun close() {
		val rest = file.length() % SECTOR
		if (rest > 0) file.setLength(file.length() + SECTOR - rest)
		file.close()
	}

	override fun isDirty() = false

	private companion object {
		const val SECTOR = 4096
	}
}
