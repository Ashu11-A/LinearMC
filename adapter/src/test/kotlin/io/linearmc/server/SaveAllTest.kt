package io.linearmc.server

import io.linearmc.config.Format
import io.linearmc.server.mixinhost.HostExtension
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readText
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir

@Timeout(120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(HostExtension::class)
class SaveAllTest {
	@TempDir
	lateinit var folder: Path

	private fun start(name: Any, coupled: Boolean = true, format: Format = Format.LINEAR): FakeServer {
		RegionSave.patience = 20_000
		return FakeServer.start(Files.createDirectories(folder.resolve("$name")), format, coupled).also {
			it.level.marker = 5
			it.players.player.marker = 5
		}
	}

	private fun FakeServer.failed() = Regex(""""failed":(\d+)""").find(marker.readText())!!.groupValues[1].toInt()

	@Test
	fun chunksThenPlayersThenMarker() {
		for (format in Format.entries) for (coupled in listOf(true, false)) {
			val server = start("$format $coupled", coupled, format)
			val result = Host.start { tick { RegionSave.saveEverything(server, true, true, true) } }
			Thread.sleep(200)
			assertFalse(server.players.file.exists() || server.marker.exists(), "the chunk is not written yet")
			server.level.open = true
			assertTrue(result.get())
			assertEquals(5, server.players.written())
			assertEquals(0, server.failed())
			assertFalse(server.players.file.getLastModifiedTime() > server.marker.getLastModifiedTime())
			val region = folder.resolve("$format $coupled/world/region/r.0.0${format.extension}")
			assertFalse(region.getLastModifiedTime() > server.players.file.getLastModifiedTime())
			server.end()
		}
	}

	@Test
	fun plainSaveAllDoesNotWait() {
		for (coupled in listOf(true, false)) {
			val server = start(coupled, coupled)
			assertTrue(tick { RegionSave.saveEverything(server, true, false, true) })
			assertEquals(if (coupled) null else 5, server.players.written())
			server.level.open = true
			until("the player file") { server.players.written() == 5 }
			assertFalse(server.marker.exists())
			server.end()
		}
	}

	// The marker is written after a failure too, because programs read the number of failures from it. It must never say 0.
	@Test
	fun failureNeverLooksLikeSuccess() {
		val server = start("broken")
		RegionSave.patience = 1000
		server.level.open = true
		server.level.broken = true
		assertFalse(tick { RegionSave.saveEverything(server, true, true, true) })
		assertTrue(server.failed() > 0)
		assertFalse(server.players.file.exists(), "its chunk is not on disk")
		server.end()
	}

	@Test
	fun mainThreadWaitHasALimit() {
		val server = start("limit")
		assertEquals(20_000, RegionSave.patience)
		RegionSave.patience = 300
		server.level.stuck = true
		val begin = System.nanoTime()
		assertFalse(tick { RegionSave.saveEverything(server, true, true, true) })
		assertTrue(System.nanoTime() - begin < 10_000_000_000)
		assertTrue(server.failed() > 0)
		server.end()
	}

	// A plugin may run save-all flush in its onDisable, on the thread that stops the server.
	@Test
	fun flushInsideTheStop() {
		for (saved in listOf(false, true)) {
			val server = start("stop $saved")
			server.level.open = true
			tick {
				HostSave.beginStop()
				if (saved) server.players.saveAll()
				val begin = System.nanoTime()
				assertTrue(RegionSave.saveEverything(server, true, true, true))
				assertTrue(System.nanoTime() - begin < 10_000_000_000)
				assertEquals(listOf(0, 5), listOf(server.failed(), server.players.written()))
				server.players.player.marker = 6
				server.players.saveAll()
				assertEquals(5, server.players.written(), "the stop still saves the last chunks first")
				server.level.shutdown()
				HostSave.finishStop()
			}
			assertEquals(6, server.players.written())
			server.end()
		}
	}

	// Regions as in Folia, whose threads run a task only when the test says so.
	private class Regions(val server: FakeServer, vararg regions: Set<Long>) : RegionHost {
		val regions = regions.mapTo(ArrayList()) { it.toMutableSet() }
		val tasks = LinkedHashMap<Long, Runnable>()
		var lost = 0L // the section whose task is refused
		var saves = 0
		private var now: Set<Long>? = null

		fun run(section: Long) = tick {
			now = regions.single { section in it }
			tasks.remove(section)!!.run()
			now = null
		}

		override fun region() = now
		override fun level() = server.level.takeIf { now != null }
		@Suppress("UNCHECKED_CAST")
		override fun sections(region: Any) = region as Set<Long>
		override fun sections(level: ServerLevel) = regions.flatten()
		override fun queue(level: ServerLevel, section: Long, task: Runnable) = (section != lost).also { if (it) tasks[section] = task }
		override fun global(task: Runnable) = task.run()
		override fun saveShared(server: MinecraftServer) = false
		override fun saveChunks(level: ServerLevel, flush: Boolean) {
			assertFalse(flush, "the thread of a region must not wait")
			saves++
			FakeLevel.saveChunks(server.level.manager, false)
		}
	}

	private val messages = CopyOnWriteArrayList<String>()

	@Test
	fun everyRegionIsSavedByItsOwnThread() {
		val server = start("regions")
		val host = Regions(server, setOf(1, 2), setOf(3), setOf(4))
		RegionHost.current = host
		RegionSave.run(server.source(messages), true)
		assertEquals(listOf("Saving regions (4 region sections)"), messages)
		host.run(1)
		// The region of section 3 joins the one that is saved already, and its chunks still have to be saved.
		host.regions.first() += host.regions.removeAt(1)
		host.run(2)
		assertEquals(1, host.saves)
		host.run(3)
		assertEquals(2, host.saves)
		server.level.open = true
		Thread.sleep(200)
		assertFalse(server.marker.exists(), "one region is not saved yet")
		host.run(4)
		until("the result") { messages.size == 2 }
		assertEquals(listOf(3, 0, 5), listOf(host.saves, server.failed(), server.players.written()))
		assertEquals(Component.translatable("commands.save.success").string, messages.last())
		server.end()
	}

	@Test
	fun regionThatCannotBeSavedIsReported() {
		val server = start("refused")
		server.level.open = true
		val host = Regions(server, setOf(1), setOf(2))
		host.lost = 2
		RegionHost.current = host
		RegionSave.run(server.source(messages), true)
		host.run(1)
		until("the result") { messages.size == 2 }
		assertEquals(1, server.failed())
		assertTrue(", 1 failed, " in messages.last(), messages.last())
		server.end()
	}
}
