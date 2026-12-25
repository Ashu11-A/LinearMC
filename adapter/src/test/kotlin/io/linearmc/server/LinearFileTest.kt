package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.convert.ConvertListener
import io.linearmc.convert.Converter
import io.linearmc.convert.From
import io.linearmc.flush.FolderFlush
import io.linearmc.server.mixinhost.HostExtension
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.random.Random
import net.jpountz.lz4.LZ4BlockOutputStream
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.IntTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.visitors.CollectFields
import net.minecraft.nbt.visitors.FieldSelector
import net.minecraft.util.worldupdate.RegionStorageUpgrader
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionStorageInfo
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir

@Timeout(120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(HostExtension::class)
class LinearFileTest {
	@TempDir
	lateinit var folder: Path

	private fun names() = folder.listDirectoryEntries("r.*").map { it.name }.toSet()

	private fun use(format: Format, cache: Int = 256) {
		Host.beforeSave {}
		Host.cache(cache)
		Config.force(folder, format)
	}

	@Test
	fun existingWorldKeepsItsFormat() {
		for ((x, format) in Format.entries.withIndex()) {
			use(format)
			Host.storage(folder).use { it.save(x * 32, 0, x) }
		}
		assertEquals(setOf("r.0.0.mca", "r.1.0.linear"), names())
		Files.copy(Path.of("../core/src/test/resources/golden/blinear-master/r.-3.7.b_linear"), folder.resolve("r.-3.7.b_linear"))
		for (format in Format.entries) {
			use(format)
			Host.storage(folder).use { storage ->
				for (x in 0..1) {
					assertEquals(x, storage.load(x * 32, 0))
					storage.save(x * 32 + 1, 0, 7)
				}
				assertTrue((0 until 1024).any { storage.handle(-96, 224).hasChunk(ChunkPos(-96 + it % 32, 224 + it / 32)) })
			}
			assertEquals(setOf("r.0.0.mca", "r.1.0.linear", "r.-3.7.b_linear"), names())
			Host.storage(folder).use { for (x in 0..1) assertEquals(listOf(x, 7), listOf(it.load(x * 32, 0), it.load(x * 32 + 1, 0))) }
		}
	}

	@Test
	fun everyWayToWrite() {
		use(Format.LINEAR)
		val packers = listOf<(OutputStream) -> OutputStream>({ GZIPOutputStream(it) }, { DeflaterOutputStream(it) }, { it }, { LZ4BlockOutputStream(it) })
		Host.storage(folder).use { storage ->
			storage.save(0, 0, 50)
			val file = storage.handle(0, 0) as LinearFile
			assertEquals(10, file.region.read(0)!!.read(), "the direct way stores plain NBT")
			for ((id, packer) in packers.withIndex()) {
				val body = ByteArrayOutputStream()
				DataOutputStream(packer(body)).use { NbtIo.write(chunk(id + 1, 0, id), it) }
				file.write(ChunkPos(id + 1, 0), ByteBuffer.allocate(5 + body.size()).putInt(1 + body.size()).put((id + 1).toByte()).put(body.toByteArray()).flip())
				assertEquals(id, storage.load(id + 1, 0))
			}
			storage.write(ChunkPos(9, 0), chunk(9, 0, 9))
			assertEquals(9, storage.read(ChunkPos(9, 0))!!.getInt("marker").get())
			storage.save(0, 0, null)
			assertNull(storage.load(0, 0))
			storage.write(ChunkPos(9, 0), null)
			assertNull(storage.read(ChunkPos(9, 0)))
			file.write(ChunkPos(1, 0), ByteBuffer.allocate(0))
			assertFalse(file.hasChunk(ChunkPos(1, 0)))
		}
	}

	// The region that finishWrite gets can be another object than the one of startWrite, and of the other kind.
	@Test
	fun preparedWriteGoesToAnyFile() {
		use(Format.LINEAR)
		Files.createDirectories(folder.resolve("region"))
		val anvil = RegionFile(RegionStorageInfo("world", Level.OVERWORLD, "chunk"), folder.resolve("region/r.0.0.mca"), folder, false)
		Host.storage(folder).use { storage ->
			storage.save(0, 0, 1)
			val linear = storage.handle(0, 0)
			for ((x, pair) in listOf(linear to anvil, anvil to linear).withIndex()) {
				val write = HostFiles.startWrite(pair.first, chunk(x + 1, 0, x), ChunkPos(x + 1, 0))
				NbtIo.write(write.input(), write.output())
				repeat(2) { write.output().close() }
				write.write().run(pair.second)
				assertEquals(x, pair.second.marker(x + 1, 0))
			}
		}
		anvil.close()
	}

	// A thread got the file and another one evicted it. Everything the first one does must count.
	@Test
	fun evictedFileStillWorks() {
		use(Format.LINEAR, cache = 1)
		val storage = Host.storage(folder)
		for (x in 0..3) storage.save(x, 0, x)
		val stale = storage.handle(0, 0) as LinearFile
		storage.save(32, 0, 1)
		assertEquals(0, stale.marker(0, 0))
		stale.write(ChunkPos(0, 0), nbt(chunk(0, 0, 10))) // while the region is not in the cache
		assertEquals(10, storage.load(0, 0))
		assertTrue(stale !== storage.handle(0, 0))
		stale.getChunkDataOutputStream(ChunkPos(1, 0)).use { NbtIo.write(chunk(1, 0, 11), it) } // while the region is open again
		stale.clear(ChunkPos(2, 0))
		val fields = CollectFields(FieldSelector(IntTag.TYPE, "marker"))
		storage.scanChunk(ChunkPos(1, 0), fields)
		assertEquals(chunk(0, 0, 11).get("marker"), (fields.result as CompoundTag).get("marker"))
		storage.save(32, 0, 2)
		stale.write(ChunkPos(3, 0), nbt(chunk(3, 0, 13)))
		storage.close()
		assertThrows(IOException::class.java, { stale.write(ChunkPos(0, 0), nbt(chunk(0, 0, 99))) }, "nothing would save it")
		Host.storage(folder).use { again -> assertEquals(listOf(10, 11, null, 13), (0..3).map { again.load(it, 0) }) }
	}

	// The server remembers a region without a file as missing, so there must be a file before anything is saved.
	@Test
	fun newRegionIsNeverMissing() {
		use(Format.LINEAR, cache = 1)
		val storage = Host.storage(folder)
		val prepared = storage.`moonrise$startWrite`(0, 0, chunk(0, 0, 5)) // opens the region
		storage.save(32, 0, 1)
		assertNull(storage.load(1, 0), "another chunk, before the first write")
		storage.save(32, 0, 2)
		Host.beforeSave { throw IOException("test") } // the disk is full from now on
		storage.`moonrise$finishWrite`(0, 0, prepared)
		assertThrows(IOException::class.java) { storage.save(64, 0, 1) }
		assertFalse(FolderFlush.of(folder).run { flush(true); !FolderFlush.isDirty(folder) })
		assertEquals(2, storage.load(32, 0)) // evicts the first region, which cannot be saved
		assertEquals(5, storage.load(0, 0))
		assertFalse(storage.`moonrise$doesRegionFileNotExistNoIO`(0, 0))
		assertThrows(IOException::class.java) { storage.close() }
		Host.storage(folder).use { again ->
			assertEquals(5, again.load(0, 0), "closing failed too")
			Host.beforeSave {}
			again.flush()
		}
		Host.storage(folder).use { assertEquals(listOf(5, 2), listOf(it.load(0, 0), it.load(32, 0))) }
	}

	// On 26.3 readData holds the monitor of the file while it reads.
	@Test
	fun readingDoesNotWaitForTheEviction() {
		use(Format.LINEAR, cache = 1)
		Host.storage(folder).use { storage ->
			storage.save(32, 0, 2)
			storage.save(0, 0, 1)
			val stale = storage.handle(0, 0) as LinearFile
			val saving = CountDownLatch(1)
			val go = CountDownLatch(1)
			Host.beforeSave { if (it == "write") { saving.countDown(); go.await(60, SECONDS) } }
			val evictor = Host.start { storage.load(32, 0) }
			assertTrue(saving.await(30, SECONDS))
			assertEquals(1, Host.start { synchronized(stale) { stale.marker(0, 0) } }.get(30, SECONDS))
			assertEquals(1, Host.start { storage.load(0, 0) }.get(30, SECONDS), "opened again")
			go.countDown()
			assertEquals(2, evictor.get(30, SECONDS))
		}
	}

	// Each thread has its own chunks in regions that all threads use, with a cache too small for them.
	@Test
	fun nothingIsLostWhileRegionsComeAndGo() {
		use(Format.LINEAR, cache = 2)
		val storage = Host.storage(folder)
		val threads = List(6) { z ->
			Host.start {
				val random = Random(z)
				val expected = HashMap<Int, Int?>()
				repeat(1500) { round ->
					val x = random.nextInt(6) * 32 + random.nextInt(4)
					when (random.nextInt(8)) {
						in 0..2 -> { storage.save(x, z, round); expected[x] = round }
						3 -> { storage.write(ChunkPos(x, z), chunk(x, z, round)); expected[x] = round }
						4 -> { storage.save(x, z, null); expected[x] = null }
						else -> assertEquals(expected[x], storage.load(x, z), "chunk $x $z in round $round")
					}
				}
				expected
			}
		}
		val expected = threads.map { it.get(100, SECONDS) }
		storage.close()
		Host.storage(folder).use { again -> for ((z, chunks) in expected.withIndex()) for ((x, marker) in chunks) assertEquals(marker, again.load(x, z), "chunk $x $z") }
	}

	// A thread has found an .mca file when the save of an evicted Linear region begins. The server closes a file that leaves its cache at once,
	// so a save between finding and using it would give the others the time for that.
	@Test
	fun nothingIsSavedBetweenFindingAndUsingAFile() {
		for ((x, format) in listOf(Format.ANVIL, Format.LINEAR, Format.LINEAR).withIndex()) {
			use(format)
			Host.storage(folder).use { it.save(x * 32, 0, x) }
		}
		use(Format.LINEAR, cache = 1)
		Host.storage(folder).use { storage ->
			fun evict() { // leaves a region with changes to the next operation that ends
				storage.save(32, 0, 7)
				storage.handle(64, 0)
			}
			val prepared = storage.`moonrise$startWrite`(0, 0, chunk(0, 0, 5))
			val steps = listOf<() -> Unit>(
				{ storage.`moonrise$finishWrite`(0, 0, prepared) },
				{ assertEquals(5, storage.load(0, 0)) },
				{ storage.write(ChunkPos(0, 0), chunk(0, 0, 6)) },
				{ assertEquals(6, storage.read(ChunkPos(0, 0))!!.getInt("marker").get()) },
				{ storage.scanChunk(ChunkPos(0, 0), CollectFields(FieldSelector(IntTag.TYPE, "marker"))) },
				{ storage.save(0, 0, 8) },
			)
			var saves = 0
			for (step in steps) {
				evict()
				Host.beforeSave {
					if (it == "write") {
						saves++
						storage.handle(64, 0) // another thread needs the only place in the cache
					}
				}
				step()
				Host.beforeSave {}
			}
			assertTrue(saves > 0)
			assertEquals(listOf(8, 7), listOf(storage.load(0, 0), storage.load(32, 0)))
		}
	}

	@Test
	fun regionConvertedWhileOpen() {
		use(Format.LINEAR, cache = 1)
		val storage = Host.storage(folder)
		storage.save(0, 0, 1)
		val stale = storage.handle(0, 0) as LinearFile
		val (prepared, late) = listOf(1 to 4, 2 to 6).map { (x, marker) -> storage.`moonrise$startWrite`(x, 0, chunk(x, 0, marker)) }
		storage.save(32, 0, 1)
		storage.flush()
		val name = HostFiles.name(folder, 0, 0)
		Converter(listOf(folder), From.ANY, Format.ANVIL, 6, 1, object : ConvertListener {}).use { assertEquals(2, it.run().converted) }
		assertTrue(HostFiles.exists(folder.resolve(name)), "a lookup that began before the conversion would take the region for a missing one")
		assertEquals(1, storage.load(0, 0))
		assertFalse(storage.handle(0, 0) is LinearFile)
		stale.write(ChunkPos(0, 0), nbt(chunk(0, 0, 9))) // the server has the .mca file open
		assertEquals(9, storage.load(0, 0))
		val found = storage.handle(0, 0)
		storage.save(33, 0, 3) // and now it has not
		prepared.write().run(stale)
		late.write().run(found)
		assertEquals(listOf(4, 6, null), (1..3).map { stale.marker(it, 0) })
		assertEquals(4, storage.load(1, 0))
		storage.save(0, 0, 2)
		assertEquals(2, stale.marker(0, 0), "not what the old region had")
		stale.clear(ChunkPos(1, 0))
		assertFalse(stale.hasChunk(ChunkPos(1, 0)))
		storage.close()
		assertThrows(IOException::class.java, { stale.write(ChunkPos(0, 0), nbt(chunk(0, 0, 99))) }, "another storage may have the file open")
		assertEquals(setOf("r.0.0.mca", "r.1.0.mca"), names())
		Host.storage(folder).use { assertEquals(listOf(2, null, 1, 3), listOf(it.load(0, 0), it.load(1, 0), it.load(32, 0), it.load(33, 0))) }
	}

	@Test
	fun brokenLinkStopsTheLookup() {
		use(Format.LINEAR)
		Files.createSymbolicLink(folder.resolve("r.0.0.linear"), folder.resolve("gone"))
		Host.storage(folder).use { storage ->
			assertThrows(IOException::class.java) { storage.load(0, 0) }
			assertThrows(IOException::class.java) { storage.save(0, 0, 1) }
		}
	}

	@Test
	fun openRegionsShareOneTemporaryFile() {
		use(Format.LINEAR)
		fun temporary() = Path.of(System.getProperty("java.io.tmpdir")).listDirectoryEntries("linearmc*").toSet()
		val before = temporary()
		Host.storage(folder).use { storage ->
			for (x in 0 until 256) storage.save(x * 32, 0, x)
			assertTrue((temporary() - before).size <= 1)
			for (x in 0 until 256) assertEquals(x, storage.load(x * 32, 0))
		}
		assertEquals(256, names().size)
	}

	@Test
	fun upgraderSeesEveryFormat() {
		for ((x, format) in Format.entries.withIndex()) {
			use(format)
			Host.storage(folder).use { it.save(x * 32 + x, 3, x) }
		}
		Files.copy(folder.resolve("r.1.0.linear"), folder.resolve("r.0.0.linear")) // the server uses the .mca file
		val list = RegionStorageUpgrader::class.java.getDeclaredMethod("getAllChunkPositions", RegionStorageInfo::class.java, Path::class.java).apply { isAccessible = true }
		val files = list.invoke(null, RegionStorageInfo("world", Level.OVERWORLD, "chunk"), folder) as List<*>
		val chunks = files.flatMap { file -> file!!.javaClass.getMethod("chunksToUpgrade").apply { isAccessible = true }.invoke(file) as List<*> }
		assertEquals(setOf(ChunkPos(0, 3), ChunkPos(33, 3)), chunks.toSet())
		assertEquals(2, files.size)
	}

	// The upgrader writes every region to another folder and then calls it for each one.
	@Test
	fun swapKeepsTheSourceUntilTheNewRegionIsSaved() {
		val target = folder.resolve("new")
		for ((x, from) in Format.entries.withIndex()) for ((z, to) in Format.entries.withIndex()) {
			use(from)
			Config.force(target, to)
			val old = Host.storage(folder)
			old.save(x * 32, z * 32, 1)
			val source = old.handle(x * 32, z * 32).path
			val staged = target.resolve(source.name)
			assertFalse(HostFiles.swap(staged, source))
			val new = Host.storage(target)
			new.save(x * 32, z * 32, 2)
			val before = Files.readAllBytes(source)
			if (to == Format.LINEAR) {
				Host.beforeSave { throw IOException("test") }
				assertThrows(IOException::class.java) { HostFiles.swap(staged, source) }
				assertArrayEquals(before, Files.readAllBytes(source))
				Host.beforeSave {}
			}
			assertTrue(HostFiles.swap(staged, source))
			old.close()
			new.close()
			assertEquals(1, names().count { it.startsWith("r.$x.$z.") }, "${names()}")
			assertTrue("r.$x.$z${to.extension}" in names())
			assertEquals(emptyList<Path>(), target.listDirectoryEntries())
			Host.storage(folder).use { assertEquals(2, it.load(x * 32, z * 32)) }
		}
	}

	@Test
	fun cacheSearchesAreCounted() {
		use(Format.LINEAR)
		Host.storage(folder).use { storage ->
			storage.save(0, 0, 1)
			storage.load(0, 0)
			val stats = FolderFlush.snapshots().getValue("$folder")
			assertTrue(stats.hits > 0 && stats.misses > 0)
		}
	}

	private fun nbt(tag: CompoundTag) = ByteArrayOutputStream().also { NbtIo.write(tag, DataOutputStream(it)) }.let { ByteBuffer.wrap(it.toByteArray()) }
}
