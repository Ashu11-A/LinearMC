package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.convert.ConvertListener
import io.linearmc.convert.Converter
import io.linearmc.convert.From
import io.linearmc.flush.FolderFlush
import io.linearmc.region.ChunkKey
import io.linearmc.region.Regions
import io.linearmc.server.mixinhost.HostExtension
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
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
class AnvilStoreTest {
	@TempDir
	lateinit var folder: Path

	private fun convert(to: Format) = Converter(listOf(folder), From.ANY, to, 6, 1, object : ConvertListener {}).use { it.run() }

	private fun payload(seed: Int, size: Int) = Random(seed).nextBytes(size).also { it[0] = 10 }

	@Test
	fun convertsBothWays() {
		Host.cache(256)
		Regions.setAnvil(AnvilStore)
		val path = folder.resolve("r.-1.2.mca")
		// The last one does not fit in the file, so the server gives it one of its own.
		val chunks = mapOf(ChunkKey.of(-32, 64) to payload(1, 100), ChunkKey.of(-1, 95) to payload(2, 50_000), ChunkKey.of(-9, 70) to payload(3, 1_500_000))
		AnvilStore.open(path, folder).use { store ->
			for ((key, data) in chunks) store.write(key, ByteBuffer.allocate(data.size + 3).put(3, data).position(3))
			store.write(ChunkKey.of(-2, 70), ByteBuffer.wrap(payload(4, 10)))
			store.write(ChunkKey.of(-2, 70), ByteBuffer.allocate(0)) // deletes it
		}
		assertTrue(Files.exists(folder.resolve("c.-9.70.mcc")))
		FileChannel.open(path, WRITE).use { file ->
			for ((n, key) in chunks.keys.withIndex()) file.write(ByteBuffer.allocate(4).putInt(0, 1_000_000 + n), 4096L + ChunkKey.index(key) * 4)
		}
		for (format in listOf(Format.LINEAR, Format.ANVIL)) {
			assertEquals(1, convert(format).converted)
			assertEquals(path.resolveSibling("r.-1.2${format.extension}"), Regions.find(folder, -1, 2))
		}
		val header = Files.readAllBytes(path).let { ByteBuffer.wrap(it, 0, 8192).asIntBuffer() }
		AnvilStore.open(path, folder).use { store ->
			for ((n, chunk) in chunks.entries.withIndex()) {
				assertTrue(store.has(chunk.key))
				assertArrayEquals(chunk.value, store.read(chunk.key)!!.use { it.readAllBytes() })
				assertEquals(1_000_000 + n, header.get(1024 + ChunkKey.index(chunk.key)))
			}
			assertFalse(store.has(ChunkKey.of(-2, 70)))
			assertNull(store.read(ChunkKey.of(-2, 70)))
		}
	}

	// The region stays in the cache of the server during the conversion, so a flush thread adds the later changes to the .mca file.
	@Test
	fun flushThreadWritesToAConvertedRegion() {
		Host.cache(256)
		Config.force(folder, Format.LINEAR)
		Host.storage(folder).use { storage ->
			for (x in 0..2) storage.save(x, 0, x)
			storage.flush()
			assertEquals(1, convert(Format.ANVIL).converted)
			storage.save(1, 0, 11)
			storage.save(2, 0, null)
			assertTrue(FolderFlush.isDirty(folder))
			Host.start { FolderFlush.of(folder).flush(true) }.get(30, SECONDS)
			assertFalse(FolderFlush.isDirty(folder))
		}
		Host.storage(folder).use { storage ->
			assertEquals(listOf(0, 11, null), (0..2).map { storage.load(it, 0) })
			assertFalse(storage.handle(0, 0) is LinearFile)
		}
	}
}
