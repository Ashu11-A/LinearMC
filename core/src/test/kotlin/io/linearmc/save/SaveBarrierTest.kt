package io.linearmc.save

import io.linearmc.flush.FolderFlush
import io.linearmc.region.SafeFiles
import io.linearmc.region.open
import io.linearmc.region.write
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SaveBarrierTest {
	@TempDir
	lateinit var level: Path

	private val marker get() = SaveBarrier.marker(level)

	@BeforeEach
	fun start() = freshStart()

	@AfterEach
	fun stop() {
		freshEnd()
		SaveLease.change(true, true) {}
		SaveLease.configure(120)
		SaveLease.unit = TimeUnit.SECONDS
	}

	private fun begin(host: SaveHost? = null, millis: Long = 60_000) = SaveBarrier.begin(level, true, host, millis)

	private fun Ticket.seal() = CompletableFuture<SaveResult>().also { seal(it::complete) }

	private fun CompletableFuture<SaveResult>.end() = get(60, TimeUnit.SECONDS)

	private fun assertRunning(result: CompletableFuture<SaveResult>) {
		assertThrows(TimeoutException::class.java) { result.get(100, TimeUnit.MILLISECONDS) }
		assertFalse(marker.exists())
	}

	@Test
	fun ticketEndsAfterItsLastTask() {
		val ticket = begin()
		ticket.queue()
		ticket.done() // before the next one is scheduled
		ticket.queue()
		val result = ticket.seal()
		assertRunning(result)
		ticket.done()
		assertTrue(result.end().marked)
	}

	@Test
	fun markerHasTheNumbers() {
		val ticket = begin()
		val regions = listOf(Any(), Any())
		assertEquals(listOf(true, false, true), listOf(regions[0], regions[0], regions[1]).map(ticket::claim))
		assertTrue(ticket.claim(null) && ticket.claim(null))
		ticket.fail()
		val result = ticket.seal().end()
		assertEquals("""{"id":1,"startMs":${result.startMillis},"endMs":${result.endMillis},"regions":4,"failed":1}""" + "\n", text(marker))
		assertEquals("save-all 1: 4 region(s), 1 failed, ${result.endMillis - result.startMillis} ms, marker written", result.summary())
		assertEquals(listOf(marker), marker.parent.listDirectoryEntries())
	}

	// Chunk writes, then player files, then the storages and every region file, then the marker.
	@Test
	fun markerIsTheLastStep() {
		val region = open(level.resolve("region/r.0.0.linear"))
		val stats = level.resolve("stats/a.json")
		val host = TestHost()
		val write = host.task()
		val player = TestHost()
		val chunk = player.task()
		val syncing = CountDownLatch(1)
		val go = CountDownLatch(1)
		val replaced = CountDownLatch(1)
		val goOn = CountDownLatch(1)
		SafeFiles.step = {
			if (it == "sync") when (Thread.currentThread().name) {
				"background" -> { syncing.countDown(); go.await(60, TimeUnit.SECONDS) }
				"linear-coupled-save" -> { replaced.countDown(); goOn.await(60, TimeUnit.SECONDS) }
			}
		}
		region.write(1, ByteArray(10))
		Thread.ofPlatform().name("background").start { FolderFlush.of(level.resolve("region")).flush(true) }
		assertTrue(syncing.await(60, TimeUnit.SECONDS))
		CoupledSave.begin(player).use { CoupledSave.stage(stats, null, "1".toByteArray()) }
		val result = begin(host).seal()
		assertRunning(result)
		assertEquals(0, host.flushes.get())
		write.state = SaveHost.DONE
		assertRunning(result)
		assertEquals(0, host.flushes.get(), "the player files come first")
		chunk.state = SaveHost.DONE
		assertTrue(replaced.await(60, TimeUnit.SECONDS))
		assertRunning(result)
		assertEquals(0, host.flushes.get(), "a crash could still undo the rename of the player file")
		goOn.countDown()
		until("the storages are flushed") { host.flushes.get() == 1 }
		assertRunning(result) // the rename of the region file is not durable yet
		assertEquals("1", text(stats))
		go.countDown()
		assertEquals(0 to true, result.end().run { failed to marked })
	}

	@Test
	fun failuresAreCounted() {
		val host = TestHost()
		host.task().state = SaveHost.FAILED
		assertEquals(1, begin(host).seal().end().failed)
		host.tasks.clear()
		host.task()
		assertEquals(1, begin(host, 100).seal().end().failed, "a chunk write that does not end")
		host.tasks.clear()
		host.flush = { throw IOException("test") }
		assertEquals(1, begin(host).seal().end().failed)
		host.flush = {}
		val region = open(level.resolve("region/r.0.0.linear"))
		region.write(1, ByteArray(10))
		SafeFiles.step = { if (it == "force" && region.isDirty()) throw IOException("test") }
		assertEquals(1, begin(host).seal().end().failed, "a region file that cannot be written")
		SafeFiles.step = {}
		CoupledSave.backoff = 60_000
		CoupledSave.begin(TestHost { throw IOException("test") }).use { CoupledSave.stage(level.resolve("a.json"), null, ByteArray(1)) }
		assertEquals(1, begin(host, 100).seal().end().failed, "a player file that cannot be written yet")
		assertFalse(region.isDirty())
	}

	@Test
	fun markerThatCannotBeWrittenIsReported() {
		level.resolve("linear-checkpoint").writeText("not a folder")
		val result = begin().seal().end()
		assertFalse(result.marked)
		assertTrue(result.summary().endsWith("MARKER NOT WRITTEN"))
	}

	@Test
	fun idsContinueAfterARestart() {
		marker.parent.createDirectories()
		marker.writeText("""{"id":41,"startMs":1,"endMs":2,"regions":0,"failed":0}""")
		assertEquals(listOf(42L, 43L), List(2) { begin().seal().end().id })
		marker.writeText("damaged")
		assertEquals(44, begin().seal().end().id)
	}

	@Test
	fun plainSaveAllHasNoMarker() {
		val host = TestHost()
		host.task()
		val result = SaveBarrier.begin(level, false, host, 10_000).seal()
		assertTrue(result.isDone, "it ends on this thread")
		assertFalse(result.end().marked || marker.exists())
		assertTrue(result.end().summary().endsWith(" ms"))
	}

	@Test
	fun leaseTurnsSavingOn() {
		SaveLease.unit = TimeUnit.MILLISECONDS
		SaveLease.configure(50)
		val runs = AtomicInteger()
		fun off(changed: Boolean = true) = SaveLease.change(false, changed) { runs.incrementAndGet() }
		off()
		off(changed = false)
		SaveLease.change(true, false) {}
		until("saving is on again") { runs.get() == 1 }
		SaveLease.configure(2000) // the next steps must all come before the first of these leases ends
		off()
		SaveLease.change(true, true) {}
		off()
		off() // only the last one counts
		until("the last lease ends") { runs.get() == 2 }
		Thread.sleep(200)
		assertEquals(2, runs.get())
		SaveLease.configure(0)
		off()
		Thread.sleep(50)
		assertEquals(2, runs.get(), "0 means no limit")
		SaveLease.configure(-5)
		assertEquals(120, SaveLease.limit)
		assertTrue("121 s, longer than linear.save-off-max-duration (120 s)" in SaveLease.message(121))
	}
}
