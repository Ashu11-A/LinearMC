package io.linearmc.server

import io.linearmc.config.Format
import io.linearmc.save.CoupledSave
import io.linearmc.save.SaveHost
import io.linearmc.server.mixinhost.HostExtension
import java.nio.file.Files
import java.nio.file.Path
import net.minecraft.server.players.NameAndId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir

@Timeout(120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(HostExtension::class)
class CoupledTest {
	@TempDir
	lateinit var folder: Path

	private fun start(format: Format, coupled: Boolean = true) = FakeServer.start(Files.createDirectories(folder.resolve("$format $coupled")), format, coupled)

	private fun FakeServer.change(marker: Int) {
		level.marker = marker
		players.player.marker = marker
	}

	private fun FakeServer.tickSave() = tick { HostSave.savePlayers(this, players, 7) }

	// The chunk that the next start of the server finds.
	private fun FakeServer.stored() = Host.storage(marker.parent.resolveSibling("region")).use { it.load(0, 0) }

	@Test
	fun resolvedOnThisServer() {
		start(Format.LINEAR).end()
		assertTrue(HostSave.resolved())
		assertFalse(RegionSave.hasRegions())
	}

	@Test
	fun playerWaitsForTheChunk() {
		for (format in Format.entries) {
			val server = start(format)
			server.change(1)
			server.tickSave()
			assertEquals(0, server.players.interval, "the capture replaces the periodic save")
			assertEquals(1, server.players.staged())
			assertNull(PlayerHooks.load(server.players.folder, NameAndId(FakePlayer.ID, "Player"), ".dat_old"))
			Thread.sleep(100)
			assertNull(server.players.written())
			server.level.open = true
			until("the player file") { server.players.written() == 1 }
			until("nothing is staged") { server.players.staged() == null }
			assertEquals(1, server.level.storage.load(0, 0))
			server.change(2)
			server.tickSave()
			assertNull(server.players.staged(), "the next capture is not due yet")
			server.end()
		}
	}

	@Test
	fun failedChunkWriteHoldsThePlayer() {
		val server = start(Format.LINEAR)
		server.level.open = true
		server.level.broken = true
		server.change(1)
		server.tickSave()
		Thread.sleep(500)
		assertEquals(null to 1, server.players.written() to server.players.staged())
		val writes = HostSave.writes(server)!!
		assertEquals(listOf(SaveHost.FAILED), ArrayList<Any>().also(writes::listInFlight).map(writes::stateOf))
		server.level.broken = false
		server.change(2)
		tick { HostSave.save(server.players.player) { server.players.save() } }
		until("the player file") { server.players.written() == 2 }
		assertEquals(2, server.level.storage.load(0, 0))
		server.end()
	}

	@Test
	fun captureOnlyWhereItCanKeepTheOrder() {
		val server = start(Format.LINEAR)
		val player = server.players.player
		server.change(1)
		HostSave.leave(player)
		assertEquals(null to null, server.players.written() to server.players.staged(), "this thread does not own the player")
		HostSave.save(player) { server.players.save() }
		assertEquals(1, server.players.written())
		server.level.noSave = true
		server.change(2)
		server.tickSave()
		tick { HostSave.leave(player) }
		assertEquals(1 to null, server.players.written() to server.players.staged(), "save-off")
		tick { HostSave.save(player) { server.players.save() } }
		assertEquals(2, server.players.written(), "a player who quits is saved even then")
		server.level.noSave = false
		server.change(3)
		tick { HostSave.leave(player) }
		assertEquals(2 to 3, server.players.written() to server.players.staged())
		server.level.open = true
		until("the player file") { server.players.written() == 3 }
		server.end()
	}

	@Test
	fun offMeansAsBefore() {
		val server = start(Format.LINEAR, coupled = false)
		server.change(1)
		server.tickSave()
		assertEquals(7 to 1, server.players.interval to server.players.written())
		server.change(2)
		tick { HostSave.leave(server.players.player) }
		assertEquals(1, server.players.written())
		server.end()
	}

	// The server saves and removes its players first, then saves and closes the chunks. A capture from before the stop is still waiting.
	@Test
	fun stopWritesPlayersAfterTheLastChunk() {
		for (format in Format.entries) {
			val server = start(format)
			server.change(1)
			server.tickSave()
			tick {
				HostSave.beginStop()
				HostSave.beginStop()
				server.change(2)
				server.players.saveAll()
				HostSave.save(server.players.player) { server.players.save() }
				Thread.sleep(100)
				assertEquals(null to 2, server.players.written() to server.players.staged())
				server.level.open = true
				server.saveAllChunks(false, true, true)
				server.level.shutdown()
				val written = server.players.written()
				assertTrue(written == null || written == 1, "$written: only the capture from before the stop may have ended")
				val start = System.nanoTime()
				HostSave.finishStop()
				assertTrue(System.nanoTime() - start < 5_000_000_000, "a closed storage must not hold the players back")
			}
			assertEquals(2 to null, server.players.written() to server.players.staged())
			assertFalse(CoupledSave.isActive())
			assertEquals(2, server.stored())
			server.end()
		}
	}
}
