package io.linearmc.save

import io.linearmc.flush.FolderFlush
import io.linearmc.region.LinearRegion
import io.linearmc.region.RegionStore
import io.linearmc.region.SafeFiles
import io.linearmc.region.bytes
import io.linearmc.region.open
import io.linearmc.region.write
import java.io.DataInputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CoupledSaveTest {
	@TempDir
	lateinit var root: Path

	private val dat get() = root.resolve("players/data/a.dat")
	private val backup get() = root.resolve("players/data/a.dat_old")
	private val stats get() = root.resolve("players/stats/a.json")
	private val region get() = root.resolve("region/r.0.0.linear")

	@BeforeEach
	fun start() {
		freshStart()
		CoupledSave.configure(true, 20)
	}

	@AfterEach
	fun stop() = freshEnd()

	private fun save(host: SaveHost, version: Any) = CoupledSave.begin(host).use {
		CoupledSave.stage(dat, backup, "$version".toByteArray())
		PlayerFiles.writer(stats, Charsets.UTF_8).use { it.write("$version") }
	}

	private fun direct(version: Any) {
		dat.parent.createDirectories()
		PlayerFiles.replace(dat, Files.createTempFile(dat.parent, "a-", ".dat").also { it.writeText("$version") }, backup)
	}

	private fun staged(path: Path) = CoupledSave.staged(path)?.decodeToString()

	@Test
	fun filesWaitForChunkWritesAndFlush() {
		val flushing = CountDownLatch(1)
		val go = CountDownLatch(1)
		val host = TestHost { flushing.countDown(); go.await(60, TimeUnit.SECONDS) }
		val write = host.task()
		save(host, 1)
		assertFalse(CoupledSave.isCapturing())
		Thread.sleep(50)
		assertEquals(0, host.flushes.get(), "the flush would miss a chunk that is still on its way")
		write.state = SaveHost.DONE
		assertTrue(flushing.await(60, TimeUnit.SECONDS))
		Thread.sleep(50)
		assertFalse(dat.exists() || stats.exists())
		go.countDown()
		CoupledSave.await(60_000)
		assertEquals(listOf("1", "1", null), listOf(dat, stats, backup).map(::text))
		save(host, 2)
		CoupledSave.await(60_000)
		assertEquals(listOf("2", "2", "1"), listOf(dat, stats, backup).map(::text))
	}

	// Otherwise a server with many regions could not keep up, and save-all would run one barrier for each.
	@Test
	fun oneFlushServesEveryCaptureThatIsReady() {
		val go = CountDownLatch(1)
		val host = TestHost { go.await(60, TimeUnit.SECONDS) }
		repeat(20) { save(host, it) }
		val late = TestHost()
		val write = late.task()
		CoupledSave.begin(late).use { CoupledSave.stage(root.resolve("late.dat"), null, ByteArray(1)) }
		go.countDown()
		until("all but the last one are written") { text(dat) == "19" && text(stats) == "19" }
		assertTrue(host.flushes.get() <= 2, "${host.flushes}")
		assertFalse(root.resolve("late.dat").exists())
		write.state = SaveHost.DONE
		CoupledSave.await(60_000)
	}

	// The world of the older capture was removed although its region could not be saved, so the flush of the newer one says nothing about it.
	@Test
	fun flushOfANewerCaptureDoesNotHideAFailure() {
		val removed = FolderFlush.of(root.resolve("removed"))
		val region = object : RegionStore {
			@Volatile var broken = true
			override fun read(key: Long): DataInputStream? = null
			override fun write(key: Long, data: ByteBuffer) = Unit
			override fun has(key: Long) = false
			override fun isDirty() = broken
			override fun close() = Unit
			override fun flush() = if (broken) throw IOException("test") else Unit
		}
		removed.mark(region)
		val busy = CountDownLatch(1)
		val go = CountDownLatch(1)
		CoupledSave.begin(TestHost { busy.countDown(); go.await(60, TimeUnit.SECONDS) }).use { CoupledSave.stage(root.resolve("first.dat"), null, ByteArray(1)) }
		assertTrue(busy.await(60, TimeUnit.SECONDS))
		CoupledSave.begin(TestHost { removed.flush(true) }).use { CoupledSave.stage(dat, null, "1".toByteArray()) }
		CoupledSave.begin(TestHost()).use { CoupledSave.stage(stats, null, "1".toByteArray()) }
		go.countDown()
		until("the newer one is written and the older one waits") { text(stats) == "1" && CoupledSave.withheld() == 1 }
		assertFalse(dat.exists())
		region.broken = false
		CoupledSave.await(60_000)
		assertEquals("1", text(dat))
	}

	@Test
	fun failedBarrierIsRepeated() {
		val left = AtomicInteger(2)
		val host = TestHost { if (left.getAndDecrement() > 0) throw IOException("test") }
		val failed = host.task().also { it.state = SaveHost.FAILED }
		save(host, 1)
		until("the first failure") { CoupledSave.withheld() == 1 }
		host.tasks.remove(failed)
		val again = host.task()
		Thread.sleep(50)
		assertEquals(0, host.flushes.get(), "the server writes the chunk again, as another task")
		assertThrows(IllegalStateException::class.java) { CoupledSave.await(20) }
		again.state = SaveHost.DONE
		CoupledSave.await(60_000)
		assertEquals(3, host.flushes.get())
		assertEquals("1", text(dat))
		until("the capture ends") { CoupledSave.withheld() == 0 }
	}

	@Test
	fun stuckChunkWriteIsListedAgain() {
		CoupledSave.patience = 20
		val host = TestHost()
		host.task()
		save(host, 1)
		until("the time is over") { CoupledSave.withheld() == 1 }
		assertFalse(dat.exists())
		host.tasks.clear()
		CoupledSave.await(60_000)
		assertEquals("1", text(dat))
	}

	// The flush logs a region that it cannot save instead of throwing. Only the folders of this barrier count.
	@Test
	fun unsavedRegionHoldsFilesBack() {
		val other = open(root.resolve("other/r.0.0.linear"))
		val mine = open(region)
		var broken = true
		var flushing = false
		SafeFiles.step = { if (it == "force" && broken && flushing) throw IOException("test") }
		val host = TestHost {
			flushing = true
			FolderFlush.of(region.parent).flush(true)
			flushing = false
		}
		mine.write(1, "1".toByteArray())
		save(host, 1)
		until("the first failure") { CoupledSave.withheld() == 1 }
		assertFalse(dat.exists())
		broken = false
		CoupledSave.await(60_000)
		assertEquals("1", text(dat))
		host.flush = {
			CompletableFuture.runAsync {
				SafeFiles.step = { if (it == "force" && "worker" in Thread.currentThread().name) throw IOException("test") }
				FolderFlush.of(root.resolve("other")).flush(true)
			}.get()
		}
		other.write(1, "1".toByteArray())
		val failures = FolderFlush.failures.get()
		save(host, 2)
		CoupledSave.await(60_000)
		assertEquals(1, FolderFlush.failures.get() - failures)
		assertEquals("2", text(dat))
	}

	@Test
	fun newestSaveWins() {
		val slow = TestHost()
		val stuck = slow.task()
		save(slow, "old")
		save(TestHost(), "new")
		until("the newer one does not wait for the older one") { text(stats) == "new" }
		CoupledSave.await(60_000) // the older one has nothing to write, so it ends too
		assertEquals(0, slow.flushes.get())
		assertEquals("new", text(dat))
		save(slow, "staged")
		direct("direct")
		assertEquals(null to "staged", staged(dat) to staged(stats))
		stuck.state = SaveHost.DONE
		CoupledSave.await(60_000)
		assertEquals("direct" to "staged", text(dat) to text(stats))
		val gone = TestHost()
		gone.task()
		CoupledSave.direct(dat.parent.resolve("x/../a.dat")) {
			CoupledSave.begin(gone).use { CoupledSave.stage(dat, backup, "newer".toByteArray()) }
			dat.writeText("slow")
		}
		assertEquals("newer", staged(dat), "a save that began before must not drop it")
	}

	// Otherwise a player whose captures are more frequent than the barriers would never be saved.
	@Test
	fun olderSaveIsWrittenWhileTheNewerOneWaits() {
		val hosts = List(2) { TestHost() }
		val writes = hosts.map { it.task() }
		hosts.forEachIndexed { n, host -> save(host, n) }
		writes[0].state = SaveHost.DONE
		until("the older one is written") { text(stats) == "0" && text(dat) == "0" }
		assertEquals("1", staged(dat))
		writes[1].state = SaveHost.DONE
		CoupledSave.await(60_000)
		assertEquals("1", text(dat))
	}

	// Turned off by a reload while files wait: a direct save must still replace them.
	@Test
	fun turningOffKeepsTheOrder() {
		val host = TestHost()
		val write = host.task()
		save(host, "staged")
		CoupledSave.configure(false, 20)
		PlayerFiles.configure(false)
		assertTrue(PlayerFiles.isDurable())
		PlayerFiles.writer(stats, Charsets.UTF_8).use { it.write("direct") }
		write.state = SaveHost.DONE
		CoupledSave.await(60_000)
		assertEquals("staged" to "direct", text(dat) to text(stats))
		assertFalse(PlayerFiles.isDurable() || CoupledSave.isActive() || CoupledSave.isDue(null))
	}

	@Test
	fun readsSeeTheStagedSave() {
		val host = TestHost()
		val write = host.task()
		assertFalse(PlayerFiles.isReadable(stats))
		save(host, "staged")
		assertEquals("staged", staged(root.resolve("players/x/../data/a.dat")))
		assertTrue(PlayerFiles.isReadable(stats) && !stats.exists())
		assertEquals("staged", PlayerFiles.reader(stats, Charsets.UTF_8).use { it.readLine() })
		write.state = SaveHost.DONE
		CoupledSave.await(60_000)
		assertNull(staged(dat))
		assertEquals("staged", PlayerFiles.reader(stats, Charsets.UTF_8).use { it.readLine() })
	}

	@Test
	fun innerCaptureJoinsTheOuterOne() {
		val host = TestHost()
		CoupledSave.begin(host).use {}
		CoupledSave.await(100)
		CoupledSave.begin(host).use {
			save(TestHost { throw IOException("test") }, 1)
			assertTrue(CoupledSave.isCapturing())
			assertFalse(dat.exists())
		}
		CoupledSave.await(60_000)
		assertEquals("1", text(dat))
		assertEquals(1, host.flushes.get(), "none for the empty capture")
		assertThrows(IllegalStateException::class.java) { CoupledSave.stage(dat, backup, ByteArray(1)) }
	}

	@Test
	fun oneBadFileDoesNotStopTheOthers() {
		root.resolve("file").writeText("not a folder")
		CoupledSave.begin(TestHost()).use {
			CoupledSave.stage(dat, backup, "1".toByteArray())
			CoupledSave.stage(root.resolve("file/b.dat"), root.resolve("file/b.dat_old"), ByteArray(1))
			CoupledSave.stage(stats, null, "1".toByteArray())
		}
		until("the others are saved") { text(dat) == "1" && text(stats) == "1" }
		until("the bad file is tried again") { CoupledSave.withheld() == 1 }
	}

	@Test
	fun eachRegionIsDueOncePerInterval() {
		CoupledSave.configure(true, 3600)
		val region = Any()
		val wins = AtomicInteger()
		List(8) { Thread.ofPlatform().start { repeat(1000) { if (CoupledSave.isDue(region)) wins.incrementAndGet() } } }.forEach { it.join() }
		assertEquals(1, wins.get())
		assertTrue(CoupledSave.isDue(Any()) && CoupledSave.isDue(null))
		assertFalse(CoupledSave.isDue(null))
		val dead = newRegion()
		until("a dead region is forgotten") { System.gc(); dead.get() == null }
		CoupledSave.beginStop()
		assertFalse(CoupledSave.isDue(Any()) || CoupledSave.isActive())
		assertTrue(CoupledSave.isEnabled())
	}

	// In a function of its own, because a local variable would keep it.
	private fun newRegion(): WeakReference<Any> {
		val region = Any()
		CoupledSave.isDue(region)
		return WeakReference(region)
	}

	@Test
	fun stopWritesWhatIsLeft() {
		CoupledSave.backoff = 60_000
		val host = TestHost { throw IOException("test") }
		save(host, 1)
		until("the retry is far away") { CoupledSave.withheld() == 1 }
		CoupledSave.beginStop()
		val start = System.nanoTime()
		Thread.currentThread().interrupt()
		CoupledSave.finishStop(50)
		assertTrue(Thread.interrupted())
		assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(30), "the stop does not wait for the retry")
		assertEquals("1" to "1", text(dat) to text(stats))
		assertNull(staged(dat))
		save(host, 2)
		assertEquals("2" to "2", text(dat) to text(stats))
		assertEquals(1, host.flushes.get())
	}

	private fun chunk(index: Int = 1) = open(region).bytes(index)?.decodeToString()?.toInt() ?: 0

	// Fails at every step, one after the other. What is on disk then is what a crash would leave.
	@Test
	fun failureAtAnyStepLeavesTheOldOrTheNewSave() {
		val live = open(region)
		val host = TestHost { FolderFlush.of(region.parent).flush(true) }
		var version = 0
		do {
			val last = version++
			var failed = false
			val steps = CopyOnWriteArrayList<String>()
			val problem = AtomicReference<Throwable>()
			SafeFiles.step = {
				steps.add(it)
				try {
					val onDisk = chunk()
					for (file in listOf(dat, stats)) {
						val saved = text(file)?.toInt() ?: 0
						assertTrue(saved == last || saved == version, "$file has $saved in version $version")
						assertTrue(saved <= onDisk, "$file has version $saved and its chunk $onDisk")
					}
				} catch (e: Throwable) {
					problem.set(e)
				}
				if (steps.size == version) {
					failed = true
					throw IOException("test at step $version, $it")
				}
			}
			live.write(1, "$version".toByteArray())
			save(host, version)
			CoupledSave.await(60_000)
			problem.get()?.let { throw it }
			assertEquals(listOf("$version", "$version", version), listOf(text(dat), text(stats), chunk()))
		} while (failed)
		val write = listOf("open", "write", "force", "move")
		assertEquals(write + "sync" + write + write + "sync" + "sync", lastSteps(live, host))
	}

	// The steps of one save without a failure: the region with its folder, then the player files, then their folders.
	private fun lastSteps(live: LinearRegion, host: SaveHost): List<String> {
		val steps = CopyOnWriteArrayList<String>()
		SafeFiles.step = steps::add
		live.write(1, "1000".toByteArray())
		save(host, 1000)
		CoupledSave.await(60_000)
		return steps
	}

	// Two regions, slow and failing chunk writes, failing files, and save-all at the same time.
	@Test
	fun noPlayerFilePassesItsChunksInARace() {
		val players = 4
		val live = open(region)
		val accepted = AtomicIntegerArray(players) // in memory
		val captured = AtomicIntegerArray(players) // in a capture that has ended
		val host = TestHost { FolderFlush.of(region.parent).flush(true) }
		val problem = AtomicReference<Throwable>()
		fun file(player: Int) = dat.resolveSibling("$player.dat")
		fun check(player: Int, least: Int) {
			val saved = text(file(player))?.toInt() ?: 0
			val onDisk = chunk(player * 100)
			if (saved > onDisk || saved < least) problem.compareAndSet(null, AssertionError("player $player: file $saved, chunk $onDisk, captured $least"))
		}
		val saves = AtomicInteger()
		val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
		fun failing() = end - System.nanoTime() > TimeUnit.SECONDS.toNanos(1) // the save-alls of the last second succeed
		SafeFiles.step = {
			if (it == "move" || it == "sync") for (player in 0 until players) check(player, 0)
			if (it == "force" && failing() && saves.incrementAndGet() % 20 == 0) throw IOException("test")
		}
		val trusted = AtomicInteger()
		Executors.newSingleThreadExecutor().use { io ->
			val random = Random(1)
			fun submit(player: Int, task: TestHost.Task): Unit = io.execute {
				Thread.sleep(random.nextLong(3))
				if (failing() && random.nextInt(20) == 0) {
					submit(player, host.task())
					task.state = SaveHost.FAILED
				} else {
					live.write(player * 100, "${accepted[player]}".toByteArray())
					task.state = SaveHost.DONE
				}
				host.tasks.remove(task)
			}
			Executors.newFixedThreadPool(3).use { pool ->
				val regions = List(2) { n ->
					pool.submit {
						val ticks = Random(n)
						while (System.nanoTime() < end) {
							val player = ticks.nextInt(players / 2) * 2 + n
							val version = accepted.incrementAndGet(player)
							CoupledSave.begin(host).use {
								submit(player, host.task())
								CoupledSave.stage(file(player), file(player).resolveSibling("$player.dat_old"), "$version".toByteArray())
							}
							captured[player] = version
							Thread.sleep(ticks.nextLong(5))
						}
					}
				}
				val saveAll = pool.submit {
					while (System.nanoTime() < end || trusted.get() == 0) {
						val least = IntArray(players) { captured[it] }
						val sealed = CompletableFuture<SaveResult>()
						SaveBarrier.begin(root, true, host, 20_000).seal(sealed::complete)
						val result = sealed.get(120, TimeUnit.SECONDS)
						if (result.failed > 0) {
							check(System.nanoTime() - end < TimeUnit.SECONDS.toNanos(20)) { "no save-all without a failure in the 20 s after the race, the last one: ${result.summary()}" }
							continue
						}
						for (player in 0 until players) check(player, least[player])
						trusted.incrementAndGet()
					}
				}
				(regions + saveAll).forEach { it.get(180, TimeUnit.SECONDS) }
			}
			SafeFiles.step = {}
			CoupledSave.await(60_000)
		}
		problem.get()?.let { throw it }
		println("Race: ${accepted.let { a -> (0 until players).sumOf(a::get) }} captures, ${host.flushes} barriers, ${saves.get() / 20} failed files, $trusted save-alls without a failure")
		for (player in 0 until players) assertEquals("${accepted[player]}", text(file(player)))
	}
}
