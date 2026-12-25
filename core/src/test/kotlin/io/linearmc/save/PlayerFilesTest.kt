package io.linearmc.save

import io.linearmc.region.SafeFiles
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlayerFilesTest {
	@TempDir
	lateinit var folder: Path

	private val player = "85a1efec-0000-4000-8000-00000000abcd"
	private val dat get() = folder.resolve("$player.dat")
	private val backup get() = folder.resolve("$player.dat_old")
	private val stats get() = folder.resolve("$player.json")

	@BeforeEach
	fun start() = freshStart()

	@AfterEach
	fun stop() = freshEnd()

	private fun tmp(text: String) = Files.createTempFile(folder, "$player-", ".dat").also { it.writeText(text) }

	@Test
	fun replaceKeepsThePreviousSave() {
		val steps = CopyOnWriteArrayList<String>()
		SafeFiles.step = steps::add
		PlayerFiles.replace(dat, tmp("1"), backup)
		assertEquals("1" to null, text(dat) to text(backup))
		PlayerFiles.replace(dat, tmp("2"), backup)
		PlayerFiles.replace(dat, tmp("3"), backup)
		assertEquals("3" to "2", text(dat) to text(backup))
		assertEquals(emptyList<String>(), steps, "nothing is forced on the thread that saves")
		Files.delete(backup)
		backup.resolve("x").createDirectories() // cannot be replaced
		assertThrows(IOException::class.java) { PlayerFiles.replace(dat, tmp("4"), backup) }
		assertEquals("3", text(dat))
	}

	@Test
	fun writerReplacesOnlyWhenItCloses() {
		stats.writeText("old")
		PlayerFiles.writer(stats, Charsets.UTF_8).use {}
		assertEquals("old", text(stats), "a writer that got nothing changes nothing")
		SafeFiles.step = { if (it == "move") throw IOException("test") }
		assertThrows(IOException::class.java) { PlayerFiles.writer(stats, Charsets.UTF_8).use { it.write("lost") } }
		SafeFiles.step = { if (it == "sync") throw AssertionError("the thread that saves must not wait for the disk") }
		assertEquals(listOf(stats.name) to "old", folder.listDirectoryEntries().map { it.name } to text(stats))
		PlayerFiles.writer(stats, Charsets.UTF_8).use {
			it.write("é")
			it.flush()
			assertEquals("old", text(stats))
			Thread.currentThread().interrupt()
		}
		assertTrue(Thread.interrupted(), "an interrupt neither stops the save nor gets lost")
		assertEquals(listOf(stats.name) to "é", folder.listDirectoryEntries().map { it.name } to text(stats))
		PlayerFiles.configure(false)
		PlayerFiles.writer(stats, Charsets.UTF_8).use {
			it.write("x")
			it.flush()
			assertEquals("x", text(stats), "turned off, it is the writer of the server")
		}
	}

	@Test
	fun writersOfOneFileNeverMix() {
		val texts = listOf("a".repeat(60_000), "b".repeat(40_000))
		List(4) { n -> CompletableFuture.runAsync { repeat(50) { PlayerFiles.writer(stats, Charsets.UTF_8).use { it.write(texts[n % 2]) } } } }.forEach { it.join() }
		assertTrue(stats.readText() in texts)
	}

	@Test
	fun quarantineMovesUnfinishedSaves() {
		dat.writeText("1")
		folder.resolve("notes-1.dat").writeText("other")
		folder.resolve("$player-123.dat").writeText("unfinished")
		assertEquals(1, PlayerFiles.quarantine(folder))
		assertEquals(0, PlayerFiles.quarantine(folder))
		folder.resolve("$player-123.dat").writeText("again")
		assertEquals(1, PlayerFiles.quarantine(folder))
		assertEquals(setOf("unfinished", "again"), folder.resolve("linear-quarantine").listDirectoryEntries().map { it.readText() }.toSet())
		assertTrue(dat.exists() && folder.resolve("notes-1.dat").exists())
		folder.resolve("$player-1.dat").writeText("x")
		PlayerFiles.configure(false)
		assertEquals(0, PlayerFiles.quarantine(folder))
	}

	// What a crash during a coupled save leaves has to be found at the next start.
	@Test
	fun quarantineKnowsTheFilesOfCoupledSaves() {
		val crashed = folder.resolve("crashed").createDirectories()
		SafeFiles.step = { if (it == "move") for (file in folder.listDirectoryEntries("*.dat")) Files.copy(file, crashed.resolve(file.name)) }
		CoupledSave.begin(TestHost()).use { CoupledSave.stage(dat, backup, "new".toByteArray()) }
		CoupledSave.await(60_000)
		assertEquals("new", text(dat))
		assertEquals(1, PlayerFiles.quarantine(crashed))
		assertFalse(crashed.resolve(dat.name).exists())
	}
}
