package io.linearmc.layout

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals

// The fixtures of resources/golden and their manifest, which documents its own format.
internal object Golden {
	class Chunk(val time: Int, val size: Int, val sha: String)
	class Fixture(val path: String, val layout: Layout, val grid: Int, val parts: String, val chunks: Map<Int, Chunk>, val absent: Map<Int, Int>)

	val root: Path = Path.of(Golden::class.java.getResource("/golden")!!.toURI())
	private val rows = Files.readAllLines(root.resolve("manifest.tsv")).filter { !it.startsWith("#") }.map { it.split('\t') }
	val contents = rows.filter { it[0] == "content" }.groupBy { it[1] }
		.mapValues { (_, list) -> list.associate { it[2].toInt() to Chunk(it[3].toInt(), it[4].toInt(), it[5]) } }
	val absent = rows.filter { it[0] == "absent" }.groupBy { it[1] }
		.mapValues { (_, list) -> list.associate { it[2].toInt() to it[3].toInt() } }
	val fixtures = rows.filter { it[0] == "file" }.map {
		val chunks = if (it[5] == "-") emptyMap() else contents.getValue(it[5])
		assertEquals(it[6].toInt(), chunks.size, it[1])
		Fixture(it[1], Layout.valueOf(it[2]), it[3].toInt(), it[4], chunks, absent[it[1]].orEmpty())
	}
	val rowCount = rows.size

	fun bytes(path: String): ByteArray = Files.readAllBytes(root.resolve(path))

	// Region position in the name of a fixture.
	fun parse(path: String, file: ByteArray = bytes(path)): RegionImage {
		val name = path.substringAfterLast('/').split('.')
		return LayoutReader.parse(file, name[1].toInt(), name[2].toInt())
	}

	// Opens every closed bucket, the way a region does on first use.
	fun open(image: RegionImage): RegionImage {
		val layout = if (image.layout == Layout.V2) BucketLayout.V2 else BucketLayout.V3
		for (i in image.frames.indices) {
			val bucket = BucketCodec.decode(image.frames[i] ?: continue, layout, image.grid)
			for (slot in bucket.times.indices) {
				val index = layout.index(image.grid, i, slot)
				image.chunks[index] = bucket.chunks[slot]
				image.times[index] = bucket.times[slot]
			}
		}
		return image
	}

	// Compares all 1024 positions and returns how many have a chunk.
	fun compare(name: String, image: RegionImage, chunks: Map<Int, Chunk>, absent: Map<Int, Int> = emptyMap()): Int {
		for (i in 0 until 1024) {
			val expected = chunks[i]
			val actual = image.chunks[i]
			assertEquals(expected?.size, actual?.size, "$name: size of $i")
			assertEquals(expected?.time ?: absent[i] ?: 0, image.times[i], "$name: time of $i")
			if (actual != null) assertEquals(expected!!.sha, sha(payload(image, i)), "$name: payload of $i")
		}
		return chunks.size
	}

	fun payload(image: RegionImage, index: Int): ByteArray {
		val chunk = image.chunks[index]!!
		return ByteArray(chunk.size).also { chunk.unpack(it, 0) }
	}

	private fun sha(data: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
}
