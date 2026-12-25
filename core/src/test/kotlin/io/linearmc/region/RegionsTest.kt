package io.linearmc.region

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.config.WorldValues
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RegionsTest {
	@TempDir
	lateinit var folder: Path

	private fun path(extension: String) = folder.resolve("r.-3.7$extension")

	@BeforeEach
	fun quiet() {
		LinearRegion.marker = LinearRegion.Marker {}
	}

	@AfterEach
	fun restore() {
		SafeFiles.step = {}
	}

	@Test
	fun existingRegionWinsOverFormat() {
		for (format in Format.entries) assertEquals(path(format.extension), Regions.resolve(folder, -3, 7, format))
		assertNull(Regions.find(folder, -3, 7))
		for (extension in listOf(".b_linear", ".linear", ".mca")) {
			Files.createFile(path(extension))
			assertEquals(path(extension), Regions.find(folder, -3, 7))
			for (format in Format.entries) assertEquals(path(extension), Regions.resolve(folder, -3, 7, format))
		}
	}

	// The server asks for the file it saw or would create, and the region is in another one.
	@Test
	fun opensTheFormatThatExists() {
		val fixture = fixture("blinear-master/r.-3.7.b_linear")
		copy(fixture, folder)
		check(Regions.open(path(".mca"), 6) as LinearRegion, fixture)
		Files.createFile(path(".linear")) // holds nothing, so it must not hide the other file
		check(Regions.open(path(".linear"), 6) as LinearRegion, fixture)
		val store = open(folder.resolve("other"))
		Regions.setAnvil { path, parent -> store.also { assertEquals(path(".mca") to folder, path to parent) } }
		Files.createFile(path(".mca"))
		assertSame(store, Regions.open(path(".linear").resolveSibling("r.-3.7.mca"), 6))
	}

	@Test
	fun swapWithoutMasterIsRescuedOnce() {
		val fixture = fixture("blinear-swap/r.-3.7.b_linear.swp")
		copy(fixture, folder)
		assertNull(Regions.find(folder, -3, 7))
		Files.createFile(folder.resolve("r.0.0.linear.tmp"))
		Files.createFile(folder.resolve("r.0.0.mca.tmp"))
		Files.write(folder.resolve("r.1.1.b_linear.swp"), ByteArray(100))
		Regions.prepare(folder)
		assertEquals(setOf("r.-3.7.linear", "r.0.0.mca.tmp", "r.1.1.b_linear.swp"), files(folder).keys)
		check(open(Regions.find(folder, -3, 7)!!), fixture)
		copy(fixture, folder)
		Regions.prepare(folder)
		assertTrue(Files.exists(path(".b_linear.swp")), "the second call does nothing")
	}

	@Test
	fun rescuedSwapHasTheLevelOfItsFolder() {
		val files = listOf(1, 19).map { level ->
			val (expected, actual) = listOf("expected", "actual").map { name -> copy(fixture("blinear-swap/r.-3.7.b_linear.swp"), Files.createDirectories(folder.resolve("$name$level/region"))) }
			LinearRegion(expected, level).rewrite()
			Config.world(actual.parent.parent, WorldValues(null, level, null))
			Regions.prepare(actual.parent)
			Files.readAllBytes(actual.resolveSibling("r.-3.7.linear")).also { assertArrayEquals(Files.readAllBytes(expected.resolveSibling("r.-3.7.linear")), it) }
		}
		assertFalse(files[0].contentEquals(files[1]), "the levels can be told apart")
	}

	// The second call comes during a flush, whose .tmp file it must not delete.
	@Test
	fun missingFolderIsPreparedOnce() {
		val path = folder.resolve("new/r.0.0.linear")
		Regions.prepare(path.parent)
		SafeFiles.step = { if (it == "force") Regions.prepare(path.parent) }
		open(path).use { it.write(1, payload(1)) }
		assertArrayEquals(payload(1), open(path).bytes(1))
	}

	@Test
	fun rescueNeverHidesAnvil() {
		copy(fixture("blinear-swap/r.-3.7.b_linear.swp"), folder)
		Files.write(path(".mca"), ByteArray(8192))
		val before = files(folder)
		Regions.prepare(folder)
		same(before, files(folder))
	}

	@Test
	fun swapReplacesTheSource() {
		val staging = Files.createDirectory(folder.resolve("staging"))
		fun stage(): Path = staging.resolve("r.-3.7.linear").also { file -> open(file).use { it.write(1, payload(1)) } }
		Files.write(path(".mca"), ByteArray(8192))
		assertEquals(path(".linear"), Regions.swap(stage(), path(".mca")))
		assertEquals(setOf("r.-3.7.linear"), files(folder).keys)
		Regions.swap(stage(), path(".linear"))
		assertArrayEquals(payload(1), open(path(".linear")).bytes(1))
	}

	@Test
	fun swapKeepsAnvilThatTheServerOpened() {
		Files.write(path(".mca"), ByteArray(8192))
		assertEquals(path(".mca"), Regions.hosted(path(".mca")))
		val staged = Files.createDirectory(folder.resolve("staging")).resolve("r.-3.7.linear")
		open(staged).use { it.write(1, payload(1)) }
		val before = files(folder)
		assertThrows(IOException::class.java) { Regions.swap(staged, path(".mca")) }
		same(before, files(folder))
		Regions.release(path(".mca"))
		assertEquals(path(".linear"), Regions.swap(staged, path(".mca")))
		assertEquals(path(".linear"), Regions.hosted(path(".mca")), "the region moved after the server saw it")
	}

	// B11: a region leaves the cache and is opened again before its close wrote the last chunks.
	@Test
	fun reopenWaitsForEviction() {
		val region = Regions.open(path(".linear"), 6)
		region.write(key(1), ByteBuffer.wrap(payload(1)))
		val writing = CountDownLatch(1)
		val go = CountDownLatch(1)
		SafeFiles.step = { if (it == "write") { writing.countDown(); go.await(20, TimeUnit.SECONDS) } }
		Regions.retire(path(".linear"), region)
		val eviction = CompletableFuture.runAsync { Regions.drain() }
		writing.await()
		val reopened = CompletableFuture.supplyAsync { Regions.open(path(".mca"), 6) } // the name does not matter, the region does
		assertThrows(TimeoutException::class.java) { reopened.get(200, TimeUnit.MILLISECONDS) }
		go.countDown()
		assertArrayEquals(payload(1), reopened.get(30, TimeUnit.SECONDS).bytes(1))
		eviction.get(30, TimeUnit.SECONDS)
	}

	@Test
	fun reopenFinishesAnEvictionThatNobodyClosed() {
		val region = Regions.open(path(".linear"), 6)
		region.write(key(1), ByteBuffer.wrap(payload(1)))
		Regions.retire(path(".linear"), region)
		assertArrayEquals(payload(1), Regions.open(path(".linear"), 6).bytes(1))
	}

	// Opening the older file would lose the chunks that only memory has, so the same region comes back.
	@Test
	fun evictedRegionThatCannotBeSavedComesBack() {
		val region = Regions.open(path(".linear"), 6)
		region.write(key(1), ByteBuffer.wrap(payload(1)))
		SafeFiles.step = { throw IOException("test") }
		Regions.retire(path(".linear"), region)
		Regions.drain()
		assertThrows(IOException::class.java) { Regions.settle(path(".linear")) }
		assertSame(region, Regions.open(path(".linear"), 6))
		assertArrayEquals(payload(1), region.bytes(1))
		region.write(key(2), ByteBuffer.wrap(payload(2)))
		SafeFiles.step = {}
		Regions.drain() // must not close the region, which is in use again
		region.write(key(3), ByteBuffer.wrap(payload(3)))
		region.close()
		val copy = Regions.open(path(".linear"), 6)
		for (index in 1..3) assertArrayEquals(payload(index), copy.bytes(index))
		var closes = 0
		Regions.retire(path(".mca")) { closes++; throw IOException("test") }
		repeat(2) { Regions.settle(path(".mca")) }
		assertEquals(1, closes, "a file that has nothing to save is closed once")
	}

	// The one that waits must not think that the file has everything: the other took the region back, because it cannot be saved.
	@Test
	fun settleFailsWhileOpenTakesTheRegionBack() {
		val region = Regions.open(path(".linear"), 6)
		region.write(key(1), ByteBuffer.wrap(payload(1)))
		val writing = CountDownLatch(1)
		val go = CountDownLatch(1)
		SafeFiles.step = { if (it == "write") { writing.countDown(); go.await(20, TimeUnit.SECONDS); throw IOException("test") } }
		Regions.retire(path(".linear"), region)
		val reopened = CompletableFuture.supplyAsync { Regions.open(path(".linear"), 6) }
		writing.await()
		val settled = CompletableFuture.supplyAsync { runCatching { Regions.settle(path(".linear")) } }
		Thread.sleep(100)
		go.countDown()
		assertSame(region, reopened.get(30, TimeUnit.SECONDS))
		assertTrue(settled.get(30, TimeUnit.SECONDS).exceptionOrNull() is IOException)
		assertThrows(IOException::class.java, { Regions.settle(path(".linear")) }, "still not saved")
		SafeFiles.step = {}
		region.flush()
		Regions.settle(path(".linear"))
	}

	@Test
	fun brokenLink() {
		val link = Files.createSymbolicLink(path(".linear"), folder.resolve("gone"))
		assertTrue(Regions.isBrokenLink(link, Format.LINEAR))
		assertFalse(Regions.isBrokenLink(link, Format.ANVIL))
		Files.createFile(folder.resolve("gone"))
		assertFalse(Regions.isBrokenLink(link, Format.LINEAR))
	}

	@Test
	fun warm() = Regions.warm()
}
