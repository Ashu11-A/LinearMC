package io.linearmc.flush

import io.linearmc.region.LinearRegion
import io.linearmc.region.RegionStore
import io.linearmc.region.Regions
import io.linearmc.region.SafeFiles
import io.linearmc.region.bytes
import io.linearmc.region.key
import io.linearmc.region.open
import io.linearmc.region.payload
import io.linearmc.region.resetGlobals
import io.linearmc.region.write
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FolderFlushTest {
	@TempDir
	lateinit var root: Path

	private val folder get() = root.resolve("region")
	private val flush get() = FolderFlush.of(folder)

	@BeforeEach
	fun start() {
		LinearRegion.marker = LinearRegion.TRACK
		FolderFlush.shutdown() // the pulse of an earlier pool would go on
		FolderFlush.pool = FlushPool()
		FolderFlush.configure(1, 3600)
	}

	@AfterEach
	fun stop() {
		SafeFiles.step = {} // it may fail or block the last saves
		FolderFlush.evictAll()
		FolderFlush.shutdown()
		resetGlobals()
	}

	private fun numbers() = flush.let { FolderFlush.snapshots()["$folder"]!! }

	private fun path(n: Int) = folder.resolve("r.$n.0.linear")

	private fun until(what: String, condition: () -> Boolean) {
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
		while (!condition()) {
			assertTrue(System.nanoTime() < end, "still waiting: $what")
			Thread.sleep(2)
		}
	}

	private class Stub : RegionStore {
		val flushes = AtomicInteger()
		@Volatile var broken = false
		@Volatile private var dirty = true

		override fun read(key: Long): DataInputStream? = null
		override fun write(key: Long, data: ByteBuffer) = Unit
		override fun has(key: Long) = false
		override fun close() = flush()
		override fun isDirty() = dirty
		override fun flush() {
			flushes.incrementAndGet()
			if (broken) throw IOException("test")
			dirty = false
		}
	}

	@Test
	fun normalFlushWaitsForTheAge() {
		val events = CopyOnWriteArrayList<Pair<String, Int>>()
		FolderFlush.setListener { name, files, _ -> events.add(name to files) }
		val region = open(path(0))
		region.write(1, payload(1))
		flush.flush(false)
		FolderFlush.flushLater()
		Thread.sleep(50)
		assertTrue(region.isDirty() && FolderFlush.isDirty(folder) && !Files.exists(path(0)))
		flush.flush(true)
		assertFalse(region.isDirty() || FolderFlush.isDirty(folder))
		assertArrayEquals(payload(1), open(path(0)).bytes(1))
		FolderFlush.configure(1, 0)
		region.write(1, payload(2))
		until("the pulse saves the region") { !FolderFlush.isDirty(folder) && events.size == 2 }
		assertArrayEquals(payload(2), open(path(0)).bytes(1))
		assertEquals(List(2) { "$folder" to 1 }, events)
		assertEquals(listOf(0L, 2L, 0L, 400L), numbers().run { listOf(dirty.toLong(), files, failures, rawBytes) })
	}

	@Test
	fun listenerHearsEveryBatch() {
		val events = CopyOnWriteArrayList<Triple<String, Int, Thread>>()
		val times = CopyOnWriteArrayList<Long>()
		FolderFlush.setListener { name, files, micros ->
			if (name.startsWith("$root")) events.add(Triple(name, files, Thread.currentThread()))
			times.add(micros)
		}
		val here = Thread.currentThread()
		flush.flush(true)
		assertTrue(events.isEmpty(), "nothing was saved")
		val bad = Stub().also { it.broken = true }
		(List(2) { Stub() } + bad).forEach(flush::mark)
		FolderFlush.of(root.resolve("poi")).mark(Stub())
		FolderFlush.flushAll(true)
		bad.broken = false
		assertEquals(setOf(Triple("$folder", 3, here), Triple("${root.resolve("poi")}", 1, here)), events.toSet(), "also counts the one that failed")
		assertEquals(2, events.size)
		flush.flush(true)
		assertEquals(Triple("$folder", 1, here), events.last())
		assertTrue(times.all { it in 0..TimeUnit.MINUTES.toMicros(1) }, "$times")
	}

	@Test
	fun brokenListenerLosesNothing() {
		var calls = 0
		FolderFlush.setListener { _, _, _ -> calls++; throw IllegalStateException("test") }
		val region = open(path(0))
		repeat(2) { round ->
			region.write(1, payload(round))
			flush.flush(true)
			assertArrayEquals(payload(round), open(path(0)).bytes(1))
		}
		assertEquals(2, calls)
		assertEquals(0, numbers().failures)
	}

	// An interrupt would close the channel of the file that is being written.
	@Test
	fun interruptedThreadStillSaves() {
		val region = open(path(0))
		region.write(1, payload(1))
		Thread.currentThread().interrupt()
		flush.flush(true)
		assertTrue(Thread.interrupted(), "the interrupt is kept")
		assertFalse(region.isDirty())
		assertEquals(0, numbers().failures)
		assertArrayEquals(payload(1), open(path(0)).bytes(1))
	}

	// A save that began before the forced flush belongs to it, but only when it is of the same folder.
	@Test
	fun forcedFlushWaitsForARunningSave() {
		val other = root.resolve("other/r.0.0.linear")
		val writing = CountDownLatch(1)
		val go = CountDownLatch(1)
		SafeFiles.step = { if (it == "write" && "linear-flush" in Thread.currentThread().name) { writing.countDown(); go.await(60, TimeUnit.SECONDS) } }
		val region = open(path(0))
		region.write(1, payload(1))
		FolderFlush.configure(1, 0)
		FolderFlush.flushLater()
		writing.await()
		assertTrue(FolderFlush.isDirty(folder) && region.isDirty(), "not on disk yet")
		val forced = listOf({ flush.flush(true) }, { FolderFlush.evictAll() }).map { CompletableFuture.runAsync(it) }
		open(other).write(1, payload(2))
		FolderFlush.of(other.parent).flush(true)
		assertArrayEquals(payload(2), open(other).bytes(1))
		for (task in forced) assertThrows(TimeoutException::class.java) { task.get(100, TimeUnit.MILLISECONDS) }
		go.countDown()
		for (task in forced) task.get(60, TimeUnit.SECONDS)
		assertArrayEquals(payload(1), open(path(0)).bytes(1))
	}

	// The second write finds the region dirty already, but a forced flush would not see it before the first one has registered it.
	@Test
	fun writeWaitsUntilTheRegionIsRegistered() {
		val marking = CountDownLatch(1)
		val go = CountDownLatch(1)
		LinearRegion.marker = LinearRegion.Marker { marking.countDown(); go.await(60, TimeUnit.SECONDS); LinearRegion.TRACK.mark(it) }
		val region = open(path(0))
		val first = CompletableFuture.runAsync { region.write(1, payload(1)) }
		marking.await()
		val second = CompletableFuture.runAsync { region.write(2, payload(2)) }
		assertThrows(TimeoutException::class.java) { second.get(100, TimeUnit.MILLISECONDS) }
		go.countDown()
		CompletableFuture.allOf(first, second).get(60, TimeUnit.SECONDS)
		assertTrue(FolderFlush.isDirty(folder))
	}

	// B6: a region that failed was forgotten when the folder had many others.
	@Test
	fun manyFailuresAreAllRemembered() {
		val stores = List(1024) { Stub().also { it.broken = true } }
		stores.forEach(flush::mark)
		flush.flush(true)
		until("the early saves end") { numbers().dirty == 1024 }
		assertTrue(numbers().failures >= 1024)
		assertTrue(stores.all { it.flushes.get() < 100 }, "a failed save is not repeated without a pause")
		FolderFlush.evict(folder)
		assertTrue(FolderFlush.isDirty(folder), "the folder cannot go yet")
		stores.forEach { it.broken = false }
		FolderFlush.evict(folder)
		assertTrue(stores.none { it.isDirty() })
		assertFalse(FolderFlush.isDirty(folder) || "$folder" in FolderFlush.snapshots())
	}

	@Test
	fun oldestIsSavedEarlyOverTheLimit() {
		val stores = List(514) { Stub() }
		stores.forEach(flush::mark)
		until("two are saved") { stores.count { !it.isDirty() } == 2 }
		assertEquals(stores.take(2), stores.filter { !it.isDirty() })
	}

	@Test
	fun changeAfterEvictionIsRemembered() {
		val old = flush
		val region = open(path(0))
		region.write(1, payload(1))
		FolderFlush.evict(folder)
		assertFalse(region.isDirty() || "$folder" in FolderFlush.snapshots())
		region.write(2, payload(2))
		assertTrue(FolderFlush.isDirty(folder))
		old.flush(true)
		assertArrayEquals(payload(2), open(path(0)).bytes(2))
		val late = Stub()
		old.mark(late)
		assertTrue(FolderFlush.isDirty(folder))
		flush.flush(true)
		assertFalse(late.isDirty())
	}

	@Test
	fun poolsAreNeverReplaced() {
		FolderFlush.configure(1, 0)
		val threads = ConcurrentHashMap.newKeySet<String>()
		SafeFiles.step = { threads.add(Thread.currentThread().name) }
		val regions = List(8) { open(path(it)) }
		repeat(10) { round ->
			regions.forEach { it.write(1, payload(round)) }
			if (round % 2 == 0) flush.flush(true) else FolderFlush.flushLater()
			until("round $round") { !FolderFlush.isDirty(folder) }
		}
		assertEquals(setOf("linear-flush-1"), threads.filter { "linear-flush" in it }.toSet())
		assertTrue(threads.count { "linear-barrier" in it } in 1..4, "$threads")
		val refused = CompletableFuture<Throwable?>()
		FolderFlush.pool.submit { refused.complete(runCatching { flush.flush(true) }.exceptionOrNull()) }
		assertTrue(refused.get(60, TimeUnit.SECONDS) is IllegalStateException)
	}

	@Test
	fun onlyForcedFlushesSaveDuringTheStop() {
		FolderFlush.configure(1, 0)
		FolderFlush.beginStop()
		val stores = List(600) { Stub() }
		stores.forEach(flush::mark)
		FolderFlush.flushLater()
		Thread.sleep(50)
		assertTrue(stores.all { it.isDirty() })
		FolderFlush.evictAll()
		assertTrue(stores.all { it.flushes.get() == 1 })
		FolderFlush.shutdown()
		val late = Stub()
		flush.mark(late)
		FolderFlush.flushAll(true)
		assertFalse(late.isDirty(), "a change after the threads ended is still saved")
	}

	// Everything the server does at once, with saves that fail now and then. A read never goes back in time, and neither does a file after a forced flush.
	@Test
	fun nothingIsLostInARace() {
		val (count, chunks) = 3 to 48
		FolderFlush.configure(2, 0)
		val cache = arrayOfNulls<LinearRegion>(count)
		val accepted = AtomicIntegerArray(count * chunks)
		fun get(n: Int) = synchronized(cache) { cache[n] ?: (Regions.open(path(n), 1) as LinearRegion).also { cache[n] = it } }
		fun index(chunk: Int) = chunk * 21 // several buckets
		fun version(region: LinearRegion, chunk: Int) = region.bytes(index(chunk))?.let { ByteBuffer.wrap(it).getInt() } ?: 0
		val saves = AtomicInteger()
		SafeFiles.step = { if (it == "force" && saves.incrementAndGet() % 5 == 0) throw IOException("test") }
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
		val checks = AtomicInteger()
		val jobs = List<(Random) -> Unit>(3) { writer ->
			{ random ->
				val at = random.nextInt(count * chunks / 3) * 3 + writer // each writer has its own chunks
				val version = accepted[at] + 1
				val data = ByteBuffer.wrap(payload(version, 500)).putInt(0, version)
				while (true) try {
					get(at / chunks).write(key(index(at % chunks)), data)
					break
				} catch (e: IOException) {
					if ("is closed" !in e.message!!) throw e // evicted since, so the server gets it again
				}
				accepted[at] = version
			}
		} + List(2) {
			{ random ->
				val at = random.nextInt(count * chunks)
				val least = accepted[at]
				val found = version(get(at / chunks), at % chunks)
				assertTrue(found >= least, "read version $found of chunk $at, $least was written")
			}
		} + listOf(
			{ _ -> synchronized(cache) { cache.toList() }.forEach { it?.trim(0) } },
			{ random ->
				Thread.sleep(random.nextLong(20))
				synchronized(cache) {
					val n = random.nextInt(count)
					cache[n]?.let { Regions.retire(path(n), it) }
					cache[n] = null
				}
				Regions.drain()
			},
			{ _ -> FolderFlush.flushLater(); Thread.sleep(3) },
			{ _ ->
				val least = IntArray(count * chunks) { accepted[it] }
				val failures = numbers().failures
				flush.flush(true)
				if (numbers().failures == failures) {
					for (n in 0 until count) if (Files.exists(path(n))) open(path(n)).use { file ->
						for (chunk in 0 until chunks) assertTrue(version(file, chunk) >= least[n * chunks + chunk], "chunk $chunk of $n is not on disk")
					} else assertTrue((0 until chunks).all { least[n * chunks + it] == 0 }, "region $n has no file")
					checks.incrementAndGet()
				}
			},
		)
		Executors.newFixedThreadPool(jobs.size).use { pool ->
			val tasks = jobs.mapIndexed { n, job -> pool.submit { val random = Random(n); while (System.nanoTime() < end) job(random) } }
			tasks.forEach { it.get(120, TimeUnit.SECONDS) }
		}
		assertTrue(checks.get() > 0, "no forced flush without a failure")
		SafeFiles.step = {}
		Regions.drain()
		FolderFlush.evictAll()
		assertFalse(FolderFlush.isDirty(folder))
		for (at in 0 until count * chunks) assertEquals(accepted[at], version(open(path(at / chunks)), at % chunks), "chunk $at")
	}
}
