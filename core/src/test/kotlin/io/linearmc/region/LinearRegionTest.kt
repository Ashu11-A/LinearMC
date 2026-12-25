package io.linearmc.region

import com.github.luben.zstd.Zstd
import io.linearmc.layout.BucketCodec
import io.linearmc.layout.Golden
import io.linearmc.layout.Layout
import io.linearmc.layout.LayoutReader
import io.linearmc.layout.MAX_CHUNK
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import net.jpountz.lz4.LZ4BlockOutputStream
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import sun.misc.Unsafe

class LinearRegionTest {
	@TempDir
	lateinit var folder: Path

	private val full = fixture("v3-g8/r.12.-5.linear")

	@BeforeEach
	fun quiet() {
		LinearRegion.marker = LinearRegion.Marker {}
	}

	@AfterEach
	fun restore() = resetGlobals()

	@Test
	fun newRegion() {
		val path = folder.resolve("region/r.0.0.linear")
		open(path).close()
		assertFalse(Files.exists(path.parent), "an empty region leaves no file")
		val region = open(path)
		assertNull(region.read(key(5)))
		val before = (System.currentTimeMillis() / 1000).toInt()
		region.write(5, payload(1))
		region.put(key(6), ChunkBuffer.take().also { it.write(payload(2)) }.pack(), 77)
		assertTrue(region.isDirty() && region.has(key(5)) && !region.has(key(7)))
		region.close()
		assertFalse(region.isDirty())
		assertThrows(IOException::class.java) { region.write(5, payload(3)) }
		val copy = open(path)
		assertArrayEquals(payload(1), copy.bytes(5))
		assertArrayEquals(payload(2), copy.bytes(6))
		assertTrue(copy.seconds(key(5)) - before in 0..60)
		assertEquals(77, copy.seconds(key(6)))
		copy.write(5, ByteArray(0))
		copy.write(6, ByteArray(0))
		copy.close()
		assertTrue(LayoutReader.read(path).frames.all { it == null })
	}

	@Test
	fun createAndRest() {
		val path = folder.resolve("region/r.0.0.linear")
		val region = open(path)
		region.create()
		assertTrue(LayoutReader.read(path).frames.all { it == null })
		region.write(5, payload(1))
		region.rest()
		assertArrayEquals(payload(1), open(path).bytes(5))
		region.write(6, payload(2))
		region.create() // the file already exists, so this must not replace it
		assertArrayEquals(payload(1), open(path).bytes(5))
		assertArrayEquals(payload(1), region.bytes(5))
		region.close()
		assertArrayEquals(payload(2), open(path).bytes(6))
	}

	// Reading never changes a file, and the first change turns every layout into V3 without losing a chunk or a time.
	@Test
	fun everyLayoutIsKeptUntilItChanges() {
		for ((n, fixture) in Golden.fixtures.withIndex()) {
			val path = copy(fixture, Files.createDirectory(folder.resolve("$n")))
			val before = files(path.parent)
			open(path).use { check(it, fixture) }
			same(before, files(path.parent))
			val change = mapOf(0 to payload(n), 190 to null, 1000 to payload(n + 1))
			open(path).use { region ->
				for ((index, data) in change) region.write(index, data ?: ByteArray(0))
				check(region, fixture, change)
				region.flush()
				check(region, fixture, change)
			}
			val target = path.resolveSibling(path.fileName.toString().replace(".b_linear", ".linear"))
			assertEquals(listOf(target), Files.list(path.parent).use { list -> list.filter(Files::isRegularFile).toList() }, fixture.path)
			assertEquals(Layout.V3, LayoutReader.read(target).layout)
			check(open(target), fixture, change)
		}
	}

	// Every bucket but one is replaced by a frame with a valid hash and no valid content, so opening it would fail.
	@Test
	fun opensOnlyTheBucketItNeeds() {
		val path = broken(good = 9)
		val region = open(path)
		assertArrayEquals(Golden.payload(Golden.open(Golden.parse(full.path)), 32 * 5 + 7), region.bytes(32 * 5 + 7))
		assertThrows(IOException::class.java) { region.read(key(0)) }
		assertEquals(1, Files.list(folder.resolve("linear-conflicts")).use { it.count() })
	}

	@Test
	fun unreadableBucketStillTakesNewChunks() {
		val path = broken(good = 9)
		val before = Files.readAllBytes(path)
		open(path).use { it.write(0, payload(1)) }
		val copy = Files.list(folder.resolve("linear-conflicts")).use { it.toList().single() }
		assertArrayEquals(before, Files.readAllBytes(copy))
		val region = open(path)
		assertArrayEquals(payload(1), region.bytes(0))
		assertNull(region.read(key(1)))
		assertThrows(IOException::class.java) { region.read(key(1023)) }
	}

	private fun broken(good: Int): Path {
		val image = Golden.parse(full.path)
		val junk = Zstd.compress(ByteArray(50) { 1 })
		for (b in image.frames.indices) if (b != good) {
			image.frames[b] = junk
			image.hashes[b] = BucketCodec.hash(junk)
		}
		return folder.resolve("r.12.-5.linear").also { save(it, image) }
	}

	@Test
	fun writtenChunkWinsOverClosedBucket() {
		val region = open(copy(full, folder))
		val change = mapOf(0 to payload(1), 33 to null)
		for ((index, data) in change) region.write(index, data ?: ByteArray(0))
		assertFalse(region.has(key(33)))
		check(region, full, change) // opens every bucket
		region.close()
		check(open(region.path), full, change)
	}

	@Test
	fun writeRacesWithOpeningTheBucket() = Executors.newFixedThreadPool(3).use { pool ->
		val path = copy(full, folder)
		repeat(300) { round ->
			val region = open(path)
			val start = CountDownLatch(1)
			val tasks = listOf(
				pool.submit { start.await(); region.write(1, payload(round)) },
				pool.submit { start.await(); region.has(key(0)) },
				pool.submit { start.await(); region.has(key(2)) },
			)
			start.countDown()
			tasks.forEach { it.get(120, TimeUnit.SECONDS) }
			assertArrayEquals(payload(round), region.bytes(1))
			assertTrue(region.has(key(0)) && region.has(key(2)))
		}
	}

	@Test
	fun flushChangesOnlyTheDirtyBucket() {
		for (name in listOf("v3-g8/r.12.-5.linear", "v2-g16/r.-3.7.linear")) {
			val path = copy(fixture(name), Files.createDirectory(folder.resolve(name.substringBefore('/'))))
			val before = LayoutReader.read(path)
			open(path).use { region ->
				for (index in 0 until 1024) region.has(key(index)) // an open bucket is not a changed one
				region.write(0, payload(1))
			}
			val after = LayoutReader.read(path)
			assertEquals(before.grid, after.grid)
			assertFalse(before.frames[0].contentEquals(after.frames[0]))
			for (b in 1 until before.frames.size) assertArrayEquals(before.frames[b], after.frames[b], "bucket $b of $name")
		}
	}

	@Test
	fun readsDuringClose() = Executors.newFixedThreadPool(4).use { pool ->
		val expected = Golden.open(Golden.parse(full.path))
		val path = copy(full, folder)
		repeat(30) { round ->
			val region = open(path)
			region.write(1023, payload(round))
			val start = CountDownLatch(1)
			val readers = List(3) { n ->
				pool.submit {
					start.await()
					for (index in 0 until 1023) if (index % 3 == n) assertArrayEquals(Golden.payload(expected, index), region.bytes(index))
				}
			}
			start.countDown()
			region.close()
			readers.forEach { it.get(120, TimeUnit.SECONDS) }
			assertArrayEquals(payload(round), open(path).bytes(1023))
		}
	}

	// A write during a flush is either in that flush or leaves the region dirty and reported again.
	@Test
	fun writesDuringFlushAreNotLost() = Executors.newFixedThreadPool(5).use { pool ->
		val reports = AtomicInteger()
		LinearRegion.marker = LinearRegion.Marker { reports.incrementAndGet() }
		val path = copy(full, folder)
		val region = open(path)
		val writers = List(4) { n -> pool.submit { for (round in 0 until 500) region.write(n * 250 + round % 250, payload(round)) } }
		var flushed = 0
		while (writers.any { !it.isDone } || region.isDirty()) {
			region.flush()
			flushed++
		}
		writers.forEach { it.get() }
		assertTrue(reports.get() in 1..flushed + 1, "${reports.get()} reports in $flushed flushes")
		val copy = open(path)
		for (index in 0 until 1000) assertArrayEquals(payload(index % 250 + 250), copy.bytes(index), "chunk $index")
	}

	// The sizes are only claimed: the counter of the buffer is set, and the file is sparse and mapped.
	@Test
	fun chunkLimit() {
		assertEquals(500 * 1024 * 1024, MAX_CHUNK)
		val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
		@Suppress("DEPRECATION") val count = unsafe.objectFieldOffset(ByteArrayOutputStream::class.java.getDeclaredField("count"))
		val buffer = ChunkBuffer.take()
		try {
			unsafe.putInt(buffer, count, MAX_CHUNK)
			assertFalse(buffer.isOversized())
			unsafe.putInt(buffer, count, MAX_CHUNK + 1)
			assertTrue(buffer.isOversized())
			assertTrue(allocated { assertThrows(IOException::class.java) { buffer.pack() } } < SMALL)
		} finally {
			ChunkBuffer.take()
		}
		val path = folder.resolve("big")
		RandomAccessFile(path.toFile(), "rw").use {
			it.write(10)
			it.setLength(MAX_CHUNK + 1L)
			val data = it.channel.map(FileChannel.MapMode.READ_ONLY, 0, MAX_CHUNK + 1L)
			assertTrue(allocated { assertThrows(IOException::class.java) { Envelope.unwrap(data) } } < SMALL)
			data.limit(MAX_CHUNK)
			assertEquals(MAX_CHUNK, Envelope.unwrap(data).remaining())
		}
	}

	@Test
	fun envelopes() {
		val chunk = ByteArray(200_000) { (it / 7).toByte() }.also { it[0] = 10 }
		val encoders = listOf<(OutputStream) -> OutputStream>(::GZIPOutputStream, ::DeflaterOutputStream, { it }, { LZ4BlockOutputStream(it) })
		encoders.forEachIndexed { index, encoder ->
			val body = ByteArrayOutputStream().also { out -> encoder(out).use { it.write(chunk) } }.toByteArray()
			val stored = ByteBuffer.allocate(5 + body.size).putInt(body.size + 1).put((index + 1).toByte()).put(body)
			assertArrayEquals(chunk, Envelope.serve(stored.array()), "compression ${index + 1}")
			val cut = stored.array().copyOf(stored.capacity() - 9).also { ByteBuffer.wrap(it).putInt(it.size - 4) }
			if (index != 2) assertThrows(IOException::class.java, { Envelope.serve(cut) }, "cut, compression ${index + 1}")
		}
	}
}
