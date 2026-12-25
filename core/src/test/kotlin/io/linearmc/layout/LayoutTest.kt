package io.linearmc.layout

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdOutputStream
import io.linearmc.region.SMALL
import io.linearmc.region.allocated
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LayoutTest {
	@TempDir
	lateinit var folder: Path

	private val linear = Golden.fixtures.filter { it.layout != Layout.B_LINEAR }

	@Test
	fun goldenFixtures() {
		var chunks = 0
		for (fixture in Golden.fixtures) {
			val image = if (fixture.layout == Layout.B_LINEAR) SwapReader.read(Golden.root.resolve(fixture.path.removeSuffix(".swp")))!!
			else Golden.open(LayoutReader.read(Golden.root.resolve(fixture.path)))
			assertEquals(fixture.layout, image.layout, fixture.path)
			assertEquals(fixture.grid, image.grid, fixture.path)
			chunks += Golden.compare(fixture.path, image, fixture.chunks, fixture.absent)
		}
		val swaps = Golden.fixtures.filter { it.parts == "master+swap" }.map { "${it.path}.swp" }
		val listed = Golden.fixtures.map { it.path } + swaps + listOf("manifest.tsv", "SHA256SUMS")
		val stored = Files.walk(Golden.root).use { walk ->
			walk.filter(Files::isRegularFile).map { Golden.root.relativize(it).toString() }.toList()
		}
		assertEquals(listed.sorted(), stored.sorted())
		val used = Golden.fixtures.map { it.chunks }.toSet()
		assertTrue(Golden.contents.all { (name, content) -> name == "sparse-swap" || content in used }, "unused content rows")
		assertTrue(Golden.absent.keys.all { path -> Golden.fixtures.any { it.path == path } }, "unused absent rows")
		assertEquals(Golden.rowCount, Golden.fixtures.size + Golden.contents.values.sumOf { it.size } + Golden.absent.values.sumOf { it.size })
		println("Golden: ${Golden.fixtures.size} regions in ${stored.size - 2} files, $chunks chunks, ${Golden.fixtures.size * 1024} positions, ${Golden.rowCount} manifest rows")
	}

	@Test
	fun framesAreReused() {
		for (fixture in linear.filter { it.layout == Layout.V2 || it.layout == Layout.V3 }) {
			val image = Golden.parse(fixture.path)
			val file = write(image.grid, image.frames, image.hashes)
			if (fixture.layout == Layout.V3) assertArrayEquals(Golden.bytes(fixture.path), file, fixture.path)
			val copy = Golden.parse(fixture.path, file)
			assertEquals(Layout.V3, copy.layout)
			Golden.compare(fixture.path, Golden.open(copy), fixture.chunks, fixture.absent)
		}
	}

	@Test
	fun everyLayoutBecomesV3() {
		for (fixture in linear) for (grid in intArrayOf(1, 8, 32)) {
			val image = Golden.open(Golden.parse(fixture.path))
			val frames = arrayOfNulls<ByteArray>(grid * grid)
			val hashes = LongArray(grid * grid)
			val absent = HashMap<Int, Int>()
			for (b in frames.indices) {
				val bucket = Bucket(1024 / frames.size)
				for (slot in bucket.times.indices) {
					val index = BucketLayout.V3.index(grid, b, slot)
					bucket.chunks[slot] = image.chunks[index]
					bucket.times[slot] = image.times[index]
				}
				val frame = BucketCodec.encode(bucket, 6)
				assertEquals(bucket.chunks.all { it == null }, frame == null)
				if (frame == null) continue
				frames[b] = frame
				hashes[b] = BucketCodec.hash(frame)
				for (slot in bucket.times.indices) absent[BucketLayout.V3.index(grid, b, slot)] = bucket.times[slot]
			}
			val copy = Golden.open(Golden.parse(fixture.path, write(grid, frames, hashes)))
			Golden.compare("${fixture.path} as grid $grid", copy, fixture.chunks, absent)
		}
	}

	@Test
	fun versionOneIsV1() {
		val fixture = linear.first { it.path == "v1/r.-3.7.linear" }
		val file = Golden.bytes(fixture.path)
		file[8] = 1
		Golden.compare(fixture.path, Golden.parse(fixture.path, file), fixture.chunks, fixture.absent)
	}

	@Test
	fun bitmapIsIgnored() {
		for (path in listOf("v2-g8/r.-3.7.linear", "pumpkin-g2/r.-3.7.linear")) {
			val fixture = linear.first { it.path == path }
			val file = Golden.bytes(path)
			for (i in 26 until 154) file[i] = file[i].toInt().inv().toByte()
			Golden.compare(path, Golden.open(Golden.parse(path, file)), fixture.chunks, fixture.absent)
		}
	}

	// The V1 count and length overlap the Pumpkin region position, so a position can be chosen that satisfies both.
	@Test
	fun ambiguousIsRefused() {
		val file = Golden.bytes("pumpkin-g2/r.-1.0.linear")
		val z = (file.size - 40) shl 16
		ByteBuffer.wrap(file).putInt(18, 0).putInt(22, z)
		assertTrue(assertThrows(IOException::class.java) { LayoutReader.parse(file, 0, z) }.message!!.contains("Ambiguous"))
		assertEquals(Layout.PUMPKIN, LayoutReader.parse(file.also { ByteBuffer.wrap(it).putInt(22, 5) }, 0, 5).layout)
	}

	@Test
	fun pumpkinPositionMustMatchName() {
		val file = Golden.bytes("pumpkin-g2/r.-1.0.linear")
		assertThrows(IOException::class.java) { LayoutReader.parse(file, -1, 1) }
		assertThrows(IOException::class.java) { LayoutReader.parse(file, 0, 0) }
	}

	@Test
	fun everyCutIsRefused() {
		for (path in listOf("v1", "v2-g8", "v3-g8", "pumpkin-g2").map { "$it/r.-1.0.linear" }) {
			val file = Golden.bytes(path)
			for (length in file.indices) refuse("$path cut at $length", path, file.copyOf(length))
			refuse("$path with an extra byte", path, file.copyOf(file.size + 1))
		}
	}

	@Test
	fun everyChangedByteIsRefused() {
		val path = "v3-g8/r.-1.0.linear"
		val file = Golden.bytes(path)
		for (i in file.indices) refuse("byte $i", path, file.clone().also { it[i] = (it[i].toInt() xor 0x10).toByte() })
		for (other in listOf("v2-g8", "pumpkin-g2").map { "$it/r.-1.0.linear" }) {
			val copy = Golden.bytes(other)
			copy[copy.size - 9] = (copy[copy.size - 9].toInt() xor 1).toByte()
			refuse("last frame byte of $other", other, copy)
		}
	}

	@Test
	fun unsizedFrame() {
		val golden = Golden.parse("v3-g8/r.-1.0.linear").frames.firstNotNullOf { it }
		assertTrue(Zstd.getFrameContentSize(golden) <= 0, "the Java writer declares no size")
		val payload = ByteArray(9 shl 20) { (it shr 12).toByte() }
		val bytes = ByteArrayOutputStream()
		DataOutputStream(ZstdOutputStream(bytes, 6)).use {
			it.writeInt(payload.size + 8)
			it.writeLong(77)
			it.write(payload)
		}
		val frame = bytes.toByteArray()
		assertTrue(Zstd.getFrameContentSize(frame) <= 0 && frame.size < 64 * 1024)
		val bucket = BucketCodec.decode(frame, BucketLayout.V3, 32)
		assertEquals(77, bucket.times[0])
		assertArrayEquals(payload, ByteArray(payload.size).also { bucket.chunks[0]!!.unpack(it, 0) })
		for (bomb in listOf(frame, Zstd.compress(payload))) assertTrue(
			assertThrows(IOException::class.java) { ZstdWorker.use { it.inflate(bomb, 1 shl 20) } }.message!!.contains("over"),
		)
	}

	// Pumpkin stores 64 bits. A time that does not fit must not turn into an old one.
	@Test
	fun pumpkinTimeIsCapped() {
		for ((time, seconds) in mapOf(77L to 77, Int.MAX_VALUE.toLong() to Int.MAX_VALUE, (1L shl 31) to Int.MAX_VALUE, (1L shl 40) + 5 to Int.MAX_VALUE, -1L to Int.MAX_VALUE)) {
			val frame = Zstd.compress(ByteBuffer.allocate(13).putInt(1).putLong(time).put(10).array())
			assertEquals(seconds, BucketCodec.decode(frame, BucketLayout.PUMPKIN, 32).times[0], "$time")
		}
	}

	// The hash of the frame is right, so only the check of each length can refuse it.
	@Test
	fun claimedChunkLength() {
		for (length in listOf(-1, 1, 8, 1000, MAX_CHUNK + 8, MAX_CHUNK + 9, Int.MAX_VALUE)) {
			val frame = Zstd.compress(ByteBuffer.allocate(32).putInt(length).array())
			val used = allocated { assertThrows(IOException::class.java, { BucketCodec.decode(frame, BucketLayout.V3, 32) }, "length $length") }
			assertTrue(used < SMALL, "length $length: $used bytes")
		}
		val file = Golden.bytes("v1/r.-1.0.linear")
		for (length in listOf(-1, MAX_CHUNK + 1, Int.MAX_VALUE)) {
			val raw = Zstd.decompress(file.copyOfRange(32, file.size - 8), 1 shl 20).also { ByteBuffer.wrap(it).putInt(0, length) }
			val frame = Zstd.compress(raw)
			val copy = file.copyOf(32) + frame + file.copyOfRange(file.size - 8, file.size)
			ByteBuffer.wrap(copy).putInt(20, frame.size)
			val used = allocated { assertTrue("invalid size" in assertThrows(IOException::class.java) { LayoutReader.parse(copy, -1, 0) }.message!!) }
			assertTrue(used < SMALL, "V1 size $length: $used bytes")
		}
	}

	// A size within the limits can still be false. It must not cost the memory it claims.
	@Test
	fun falseSizeTakesNoMemory() {
		val file = Golden.bytes("v1/r.-1.0.linear")
		val raw = Zstd.decompress(file.copyOfRange(32, file.size - 8), 1 shl 20).also { ByteBuffer.wrap(it).putInt(0, MAX_CHUNK) }
		val frame = Zstd.compress(raw)
		val copy = file.copyOf(32) + frame + file.copyOfRange(file.size - 8, file.size)
		ByteBuffer.wrap(copy).putInt(20, frame.size)
		assertTrue(allocated { assertThrows(IOException::class.java) { LayoutReader.parse(copy, -1, 0) } } < 16 * SMALL, "V1")
		for (size in listOf(900 shl 20, 1 shl 30)) {
			// magic, a window of 512 KiB, a size of 4 bytes, and data that is no block
			val bad = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(0xFD2FB528.toInt()).put(0x80.toByte()).put(0x48).putInt(size).put(0x19).array()
			assertEquals(size.toLong(), Zstd.getFrameContentSize(bad))
			assertTrue(allocated { assertThrows(IOException::class.java) { BucketCodec.decode(bad, BucketLayout.V3, 32) } } < 16 * SMALL, "frame of $size")
		}
		val zeros = Zstd.compress(ByteArray(64 shl 20)) // real data that is far smaller when packed
		assertEquals(64 shl 20, ZstdWorker.use { it.inflate(zeros) })
	}

	private fun refuse(what: String, path: String, file: ByteArray) {
		assertThrows(IOException::class.java, { Golden.parse(path, file) }, what)
	}

	private fun write(grid: Int, frames: Array<ByteArray?>, hashes: LongArray): ByteArray {
		val path = folder.resolve("region")
		FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
			BucketLayout.write(it, grid, frames, hashes)
		}
		return Files.readAllBytes(path)
	}
}
