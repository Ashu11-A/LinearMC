package io.linearmc.region

import io.linearmc.layout.MAX_CHUNK
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import net.jpountz.lz4.LZ4BlockInputStream

/**
 * Removes the envelope that `.mca` files put around a chunk: its length, a compression id and the compressed NBT.
 * Old Linear regions can have such chunks. A chunk that is already plain NBT is returned as it is.
 */
object Envelope {
	private const val COMPOUND: Byte = 10 // first byte of the NBT of every chunk
	private const val HEADER = 5

	@JvmStatic
	@Throws(IOException::class)
	fun unwrap(data: ByteBuffer): ByteBuffer {
		if (data.hasRemaining() && data.get(data.position()) == COMPOUND) return limit(data)
		val bytes = ByteArray(data.remaining())
		data.duplicate().get(bytes)
		return ByteBuffer.wrap(open(bytes))
	}

	/** The NBT of a chunk as [LinearRegion.read] returned it. */
	@JvmStatic
	@Throws(IOException::class)
	fun serve(stored: ByteArray): ByteArray = if (stored.isNotEmpty() && stored[0] == COMPOUND) stored else open(stored)

	// Bytes that are neither NBT nor an envelope stay as they are.
	internal fun plain(chunk: Packed): ByteArray {
		val bytes = chunk.unpack()
		return try {
			serve(bytes)
		} catch (_: IOException) {
			bytes
		}
	}

	private fun limit(data: ByteBuffer): ByteBuffer {
		if (data.remaining() > MAX_CHUNK) throw IOException("Chunk has ${data.remaining()} bytes, the limit is $MAX_CHUNK")
		return data
	}

	private fun open(bytes: ByteArray): ByteArray {
		if (bytes.size <= HEADER) throw IOException("Chunk of ${bytes.size} bytes is neither NBT nor an envelope")
		val length = ByteBuffer.wrap(bytes).getInt()
		if (length != bytes.size - 4) throw IOException("Envelope declares $length bytes but has ${bytes.size - 4}")
		val body = ByteArrayInputStream(bytes, HEADER, bytes.size - HEADER)
		val nbt = try {
			decoder(bytes[4].toInt(), body).use { it.readNBytes(MAX_CHUNK + 1) }
		} catch (e: IOException) {
			throw IOException("Cannot decode envelope with compression ${bytes[4]}: ${e.message}", e)
		}
		if (nbt.isEmpty() || nbt[0] != COMPOUND || nbt.size > MAX_CHUNK) throw IOException("Envelope with compression ${bytes[4]} does not have a chunk")
		return nbt
	}

	private fun decoder(id: Int, body: InputStream): InputStream = when (id) {
		1 -> GZIPInputStream(body)
		2 -> InflaterInputStream(body)
		3 -> body
		4 -> LZ4BlockInputStream.newBuilder().build(body)
		else -> throw IOException("unknown compression")
	}
}
