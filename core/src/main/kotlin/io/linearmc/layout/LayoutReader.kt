package io.linearmc.layout

import io.linearmc.region.Packed
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

internal const val MAGIC = 0xC3FF13183CCA9D9AuL.toLong()
internal const val MAX_FILE = 1 shl 30
internal const val MAX_CHUNK = 500 shl 20

// The layouts a region file can have on disk. Only V3 is written.
internal enum class Layout { V1, V2, V3, PUMPKIN, B_LINEAR }

// Content of a region file. Chunks and times are indexed by x + z * 32.
internal class RegionImage(
	@JvmField val layout: Layout,
	// Buckets per side in the file, or 0 when the layout has none.
	@JvmField val grid: Int,
) {
	// Closed buckets of V2 and V3; null = no chunks. Every other layout arrives in chunks, with no frames.
	@JvmField val frames = arrayOfNulls<ByteArray>(grid * grid)
	@JvmField val hashes = LongArray(grid * grid)
	@JvmField val chunks = arrayOfNulls<Packed>(1024)
	@JvmField val times = IntArray(1024)

	// Why the B_LINEAR master was refused.
	// When set, the chunks came only from the swap, and the master must be copied aside before it is replaced.
	@JvmField var broken: IOException? = null

	// Whether part of the B_LINEAR swap could not be read, so its files must not be deleted.
	@JvmField var damaged = false

	// Chunks that existed but cannot be read. They must not look absent.
	@JvmField val lost = BooleanArray(1024)

	// Opens every bucket that is still closed. V2 and V3 have the same buckets.
	fun unpack(layout: BucketLayout = BucketLayout.V3) {
		for (i in frames.indices) {
			val bucket = BucketCodec.decode(frames[i] ?: continue, layout, grid)
			for (slot in bucket.times.indices) {
				val index = layout.index(grid, i, slot)
				chunks[index] = bucket.chunks[slot]
				times[index] = bucket.times[slot]
			}
			frames[i] = null
		}
	}
}

// Reads `.linear` files. A file must fit exactly one layout; nothing is guessed.
internal object LayoutReader {
	fun read(path: Path): RegionImage = open(path, ::parse)

	// Finds out the layout of a file from its start and end, and verifies no more than that. Only a Pumpkin file is read whole.
	fun layout(path: Path): Layout = RandomAccessFile(path.toFile(), "r").use { file ->
		val start = ByteArray(32)
		file.readFully(start)
		when (val version = version(start)) {
			1 -> Layout.V1
			2 -> {
				file.seek(file.length() - 8)
				if (V1Reader.flaw(start, file.length(), file.readLong()) == null) Layout.V1 else open(path, BucketLayout.PUMPKIN::open).layout
			}
			3 -> Layout.V2
			4 -> Layout.V3
			else -> throw IOException("Unknown version $version")
		}
	}

	private fun version(file: ByteArray): Int {
		if (file.size < 9 || ByteBuffer.wrap(file).getLong() != MAGIC) throw IOException("Not a linear region")
		return file[8].toInt()
	}

	private inline fun <T> open(path: Path, parse: (ByteArray, Int, Int) -> T): T {
		val size = Files.size(path)
		if (size > MAX_FILE) throw IOException("$path has $size bytes, the limit is $MAX_FILE")
		val file = Files.readAllBytes(path)
		val name = path.fileName.toString().split('.')
		try {
			return parse(file, name.getOrNull(1)?.toIntOrNull() ?: 0, name.getOrNull(2)?.toIntOrNull() ?: 0)
		} catch (e: IOException) {
			throw IOException("Cannot read $path: ${e.message}", e)
		}
	}

	// x and z are the region position in the file name.
	fun parse(file: ByteArray, x: Int, z: Int): RegionImage = when (val version = version(file)) {
		1 -> V1Reader.read(file)
		2 -> shared(file, x, z)
		3 -> BucketLayout.V2.open(file, x, z)
		4 -> BucketLayout.V3.open(file, x, z)
		else -> throw IOException("Unknown version $version")
	}

	// V1 and Pumpkin both use version 2, so both are tried in full.
	private fun shared(file: ByteArray, x: Int, z: Int): RegionImage {
		val flaw = V1Reader.flaw(file)
		val image = try {
			BucketLayout.PUMPKIN.open(file, x, z)
		} catch (e: IOException) {
			if (flaw == null) return V1Reader.read(file)
			throw IOException("V1: $flaw; ${e.message}", e)
		}
		if (flaw == null) throw IOException("Ambiguous layout, the file fits both V1 and PUMPKIN")
		image.unpack(BucketLayout.PUMPKIN) // its frames cannot be reused in V3
		return image
	}
}
