package io.linearmc.region

import io.linearmc.layout.Golden
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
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

class DurabilityTest {
	@TempDir
	lateinit var root: Path

	private val change = mapOf(0 to payload(1), 500 to payload(2))
	private var folders = 0

	@BeforeEach
	fun quiet() {
		LinearRegion.marker = LinearRegion.Marker {}
	}

	@AfterEach
	fun restore() {
		SafeFiles.step = {}
	}

	private fun folder(): Path = Files.createDirectories(root.resolve("${folders++}/region"))

	private fun change(region: LinearRegion) = change.forEach { (index, data) -> region.write(index, data) }

	private fun fail(step: String, error: () -> Throwable) {
		SafeFiles.step = { if (it == step) throw error() }
	}

	// Files as after a failure at that step: the old region is intact, the changes stay in memory, and the next flush saves them.
	@Test
	fun failureAtEveryStep() {
		val names = listOf("v1/r.-3.7.linear", "v3-g8/r.-3.7.linear", "pumpkin-g2/r.-3.7.linear", "blinear-master-swap/r.-3.7.b_linear", "blinear-swap/r.-3.7.b_linear.swp")
		for (name in names) for (step in listOf("open", "write", "force", "move")) for (error in listOf({ IOException("test") }, { OutOfMemoryError("test") })) {
			val fixture = fixture(name)
			val path = copy(fixture, folder())
			val before = files(path.parent)
			val region = open(path)
			change(region)
			var reports = 0
			LinearRegion.marker = LinearRegion.Marker { reports++ }
			fail(step, error)
			assertThrows(error()::class.java) { region.flush() }
			assertTrue(region.isDirty())
			assertEquals(1, reports, "a failed flush reports the region again")
			same(before, files(path.parent))
			check(region, fixture, change)
			assertThrows(error()::class.java) { region.close() }
			assertTrue(region.isDirty())
			SafeFiles.step = {}
			region.close()
			assertFalse(region.isDirty())
			assertEquals(1, Files.list(path.parent).use { it.count() })
			check(open(region.path), fixture, change)
		}
	}

	@Test
	fun refusedFolderSyncDoesNotFail() {
		val path = folder().resolve("r.0.0.linear")
		fail("sync") { IOException("test") }
		open(path).use(::change)
		assertArrayEquals(change[0], open(path).bytes(0))
	}

	@Test
	fun emptyFileIsSetAside() {
		for (name in listOf("r.0.0.linear", "r.0.0.b_linear")) {
			val path = Files.createFile(folder().resolve(name))
			open(path).use(::change)
			val names = files(path.parent).keys
			assertEquals(2, names.size)
			assertTrue("r.0.0.linear" in names && names.any { it.startsWith("$name.corrupt-") }, "$names")
		}
	}

	@Test
	fun unreadableFileIsCopiedOnce() {
		val path = folder().resolve("r.0.0.linear")
		val junk = Golden.bytes("v3-g8/r.12.-5.linear").also { it[it.size / 2]++ }
		Files.write(path, junk)
		repeat(2) { assertThrows(IOException::class.java) { open(path) } }
		assertArrayEquals(junk, Files.readAllBytes(path))
		assertArrayEquals(junk, aside(path, "linear-conflicts").values.single())
	}

	@Test
	fun pumpkinOriginalIsKept() {
		val path = copy(fixture("pumpkin-g2/r.12.-5.linear"), folder())
		val original = Files.readAllBytes(path)
		open(path).use(::change)
		open(path).use { it.write(9, payload(9)) }
		assertArrayEquals(original, aside(path, "linear-legacy").values.single())
	}

	// Without the copy there would be no way back, so the original must not be replaced.
	@Test
	fun pumpkinIsNotReplacedWithoutACopy() {
		val path = copy(fixture("pumpkin-g2/r.12.-5.linear"), folder())
		val original = Files.readAllBytes(path)
		Files.createFile(path.parent.resolveSibling("linear-legacy"))
		val region = open(path)
		change(region)
		assertThrows(IOException::class.java) { region.flush() }
		assertTrue(region.isDirty())
		assertArrayEquals(original, Files.readAllBytes(path))
	}

	@Test
	fun damagedBufferedRegionIsNeverDeleted() {
		val fixture = fixture("blinear-master-swap/r.-3.7.b_linear")
		for (extension in listOf("", ".swp")) {
			val path = copy(fixture, folder())
			val file = path.resolveSibling("${path.fileName}$extension")
			Files.write(file, Files.readAllBytes(file).also { it[it.size - 2]++ })
			val before = files(path.parent)
			open(path).use(::change)
			Regions.prepare(path.parent)
			same(before, files(path.parent) - "r.-3.7.linear")
			assertArrayEquals(change[0], open(path.resolveSibling("r.-3.7.linear")).bytes(0))
			if (extension.isEmpty()) assertArrayEquals(before["r.-3.7.b_linear"], aside(path, "linear-conflicts").entries.single { ".swp" !in it.key }.value)
		}
	}

	// The last sector of the swap is chunk 700, which the master does not have. It must not look like a chunk that never existed.
	@Test
	fun lostChunkCannotBeRead() {
		val path = copy(fixture("blinear-master-swap/r.-3.7.b_linear"), folder())
		val swap = path.resolveSibling("r.-3.7.b_linear.swp")
		Files.write(swap, Files.readAllBytes(swap).also { it[it.size - 2]++ })
		val region = open(path)
		assertThrows(IOException::class.java) { region.read(key(700)) }
		assertThrows(IOException::class.java) { region.has(key(700)) }
		region.write(1, payload(1))
		region.close()
		val target = path.resolveSibling("r.-3.7.linear")
		for (reopened in listOf(region, open(target))) {
			assertThrows(IOException::class.java) { reopened.read(key(700)) }
			assertThrows(IOException::class.java) { reopened.has(key(700)) }
			assertArrayEquals(payload(1), reopened.bytes(1))
		}
		open(target).use { it.write(700, payload(7)) }
		assertArrayEquals(payload(7), open(target).bytes(700))
		open(target).use { it.write(700, ByteArray(0)) }
		assertThrows(IOException::class.java, { open(target).has(key(700)) }, "an empty bucket has no time that shows the deletion")
		open(target).use { it.write(701, payload(8)); it.write(700, ByteArray(0)) }
		assertFalse(open(target).has(key(700)), "deleted on purpose")
	}

	// A crash after the new file was written and before the old ones were deleted.
	@Test
	fun crossingIsFinishedLater() {
		val fixture = fixture("blinear-master-swap/r.-3.7.b_linear")
		val path = copy(fixture, folder())
		val old = files(path.parent)
		open(path).use { it.write(0, it.bytes(0)!!) }
		fun crash() = old.forEach { (name, bytes) -> Files.write(path.resolveSibling(name), bytes) }
		crash()
		Regions.prepare(path.parent)
		assertEquals(setOf("r.-3.7.linear"), files(path.parent).keys)
		// The same, but the new file has another chunk 0. When it is older or absent there, the old files may be the better ones.
		fun later(name: String, change: (LinearRegion) -> Unit): Pair<Path, Map<String, ByteArray>> {
			val other = Files.createDirectories(root.resolve(name).resolve("region"))
			for (file in files(path.parent) + old) Files.write(other.resolve(file.key), file.value)
			open(other.resolve("r.-3.7.linear")).use(change)
			val before = files(other)
			Regions.prepare(other)
			assertEquals(other.resolve("r.-3.7.linear"), Regions.find(other, -3, 7))
			return other to before
		}
		later("older") { it.put(key(0), ChunkBuffer.pack(ByteBuffer.wrap(payload(8))), 5) }.let { (other, before) -> same(before, files(other)) }
		later("absent") { it.write(0, ByteArray(0)) }.let { (other, before) -> same(before, files(other)) }
		// When it is newer, a later write explains the difference, and the old files move aside.
		val (other, before) = later("newer") { it.write(0, payload(8)) }
		same(before.filterKeys { it == "r.-3.7.linear" }, files(other))
		val moved = aside(other.resolve("r.-3.7.linear"), "linear-conflicts").values
		assertEquals(2, moved.size)
		for (bytes in old.values) assertTrue(moved.any { it.contentEquals(bytes) })
	}

	@Test
	fun crossingNeverReplacesAnotherRegion() {
		val path = copy(fixture("blinear-master/r.-3.7.b_linear"), folder())
		val region = open(path)
		change(region)
		open(path.resolveSibling("r.-3.7.linear")).use { it.write(3, payload(3)) }
		val before = files(path.parent)
		assertThrows(IOException::class.java) { region.flush() }
		same(before, files(path.parent))
	}

	private fun aside(path: Path, kind: String): Map<String, ByteArray> {
		assertNull(files(path.parent).keys.find { it.contains('/') }, "nothing is put inside the storage folder")
		return files(path.parent.resolveSibling(kind).resolve("region"))
	}
}
