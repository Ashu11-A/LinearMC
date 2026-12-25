package io.linearmc.convert

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.config.WorldValues
import io.linearmc.flush.FolderFlush
import io.linearmc.layout.Golden
import io.linearmc.layout.Layout
import io.linearmc.region.ChunkBuffer
import io.linearmc.region.ChunkKey
import io.linearmc.region.LinearRegion
import io.linearmc.region.Regions
import io.linearmc.region.SafeFiles
import io.linearmc.region.copy
import io.linearmc.region.files
import io.linearmc.region.fixture
import io.linearmc.region.open
import io.linearmc.region.payload
import io.linearmc.region.resetGlobals
import io.linearmc.region.same
import io.linearmc.region.write
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Collections
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.DeflaterOutputStream
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ConverterTest {
	@TempDir
	lateinit var root: Path

	private var folders = 0
	private lateinit var folder: Path

	// Follows a run and keeps every result.
	private open class Log : ConvertListener {
		val results: MutableList<FileResult> = Collections.synchronizedList(ArrayList())

		override fun onFile(result: FileResult) {
			results.add(result)
		}

		val last get() = results.last()
	}

	@BeforeEach
	fun prepare() {
		Regions.setAnvil(::AnvilFile)
		next()
	}

	@AfterEach
	fun restore() = resetGlobals()

	private fun next() {
		folder = Files.createDirectories(root.resolve("${folders++}/region"))
	}

	private fun path(extension: String, name: String = "r.-3.7") = folder.resolve(name + extension)

	private fun convert(to: Format, from: From = From.AUTO, log: Log = Log(), threads: Int = 1): Pair<Summary, Log> =
		Converter(listOf(folder), from, to, 6, threads, log).use { it.run() } to log

	private fun chunks(vararg chunks: Pair<Int, String>) = chunks.toMap().mapValues { it.value.toByteArray() }

	// Chunk i gets the time seconds + i.
	private fun write(path: Path, chunks: Map<Int, ByteArray>, seconds: Int = 1000): Path {
		if (!isAnvil(path)) {
			LinearRegion(path, 6).use { region -> for ((i, data) in chunks) region.put(ChunkKey.of(path, i), ChunkBuffer.pack(ByteBuffer.wrap(data)), seconds + i) }
			return path
		}
		AnvilFile(path, path.parent).use { file -> for ((i, data) in chunks) file.write(ChunkKey.of(path, i), ByteBuffer.wrap(data)) }
		RandomAccessFile(path.toFile(), "rw").use { file ->
			if (file.length() < 8192) file.setLength(8192)
			for (i in chunks.keys) { file.seek(4096L + i * 4); file.writeInt(seconds + i) }
		}
		return path
	}

	// The B_LINEAR region with chunks 0, 2, 190 and 700. The master has 0 and 190, the swap has newer copies of them and the only ones of 2 and 700.
	private fun buffered(vararg parts: String) {
		copy(fixture("blinear-master-swap/r.-3.7.b_linear"), folder)
		for (part in listOf(".b_linear", ".b_linear.swp")) if (part !in parts) Files.delete(path(part))
	}

	private fun source(to: Format) = if (to == Format.ANVIL) write(path(".linear"), chunks(0 to "a", 2 to "b")) else path(".b_linear").also { buffered(".b_linear") }

	// The last byte of a swap is in chunk 700.
	private fun damage(path: Path) = Files.write(path, Files.readAllBytes(path).also { it[it.size - 2]++ })

	private fun bytes(path: Path): Map<Int, ByteArray> = Content.read(path).run { chunks.indices.filter { chunks[it] != null }.associateWith { chunks[it]!!.unpack() } }

	private fun check(path: Path, chunks: Map<Int, ByteArray>) {
		val actual = bytes(path)
		assertEquals(chunks.keys, actual.keys)
		for ((i, data) in chunks) assertArrayEquals(data, actual[i], "chunk $i of $path")
	}

	private fun aside(name: String = "linear-conflicts"): Map<String, ByteArray> = folder.resolveSibling(name).resolve("region").let { if (Files.exists(it)) files(it) else emptyMap() }

	// Everything of the dimension, also what was set aside or left in the staging folder.
	private fun all() = files(folder.parent)

	private fun failed(to: Format, from: From = From.AUTO): String {
		val before = all()
		val (summary, log) = convert(to, from)
		assertEquals(0, summary.converted)
		assertEquals(Step.FAILED, summary.failures.single().step)
		same(before, all())
		return log.last.detail
	}

	// Every fixture goes to .linear, to .mca and back. Every chunk keeps its bytes and its time.
	@Test
	fun roundTripOfEveryLayout() {
		for (fixture in Golden.fixtures) {
			next()
			val source = copy(fixture, folder)
			var from = if (fixture.layout == Layout.PUMPKIN) From.PUMPKIN else From.AUTO
			var file = source
			for (to in listOf(Format.LINEAR, Format.ANVIL, Format.LINEAR)) {
				val v3 = fixture.layout == Layout.V3 && to == Format.LINEAR && file == source // nothing to do
				val rescued = fixture.path.endsWith(".swp") && file == source // a swap alone becomes a .linear file before the conversion
				assertEquals(if (v3 || rescued) 0 else 1, convert(to, from).first.converted, "${fixture.path} to $to")
				if (v3) continue
				from = From.AUTO
				file = path(to.extension, "${source.fileName}".substringBeforeLast('.'))
				assertEquals(setOf("${file.fileName}"), files(folder).keys, fixture.path)
				check(file, bytes(file))
				val content = Content.read(file)
				assertEquals(fixture.chunks.keys, bytes(file).keys, fixture.path)
				for ((i, chunk) in fixture.chunks) assertEquals(chunk.time to chunk.sha, content.times[i] to sha(content.chunks[i]!!.unpack()), "${fixture.path}: chunk $i")
			}
			assertEquals(if (fixture.layout == Layout.PUMPKIN) 1 else 0, aside("linear-legacy").size, "a copy of a Pumpkin file is the only way back")
		}
	}

	private fun sha(data: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))

	@Test
	fun bigChunkKeepsItsFile() {
		val chunks = mapOf(5 to payload(5, 4_000_000), 6 to payload(6))
		write(path(".mca"), chunks)
		convert(Format.LINEAR)
		check(path(".linear"), chunks)
		Files.delete(folder.resolve("c.-91.224.mcc")) // left from before
		convert(Format.ANVIL)
		assertEquals(setOf("r.-3.7.mca", "c.-91.224.mcc"), files(folder).keys)
		check(path(".mca"), chunks)
	}

	// The names of the path of the world are also names of files that are not ours.
	@Test
	fun onlyItsOwnFilesAreDeleted() {
		val decoys = listOf(Files.createFile(Path.of("${root.fileName}")), Files.createDirectory(Path.of("new_region")))
		try {
			for (to in Format.entries) {
				source(to)
				var retries = 0
				val log = object : Log() {
					override fun onRetry(source: Path, attempt: Int, reason: String) {
						retries++
					}
				}
				assertEquals(1, convert(to, log = log).first.converted)
				assertEquals(0, retries)
				assertTrue(decoys.all(Files::exists))
				next()
			}
		} finally {
			decoys.forEach(Files::deleteIfExists)
		}
	}

	// First row of the rule for two files.
	@Test
	fun unreadableTargetIsSetAside() {
		val good = chunks(1 to "a", 2 to "b")
		write(path(".mca"), good)
		val junk = ByteArray(10) { 3 }
		Files.write(path(".linear"), junk)
		assertEquals(1, convert(Format.LINEAR).first.converted)
		check(path(".linear"), good)
		assertArrayEquals(junk, aside().values.single())
		// An .mca takes its .mcc files along, and a name that is already there is not replaced.
		repeat(2) {
			val external = Files.write(folder.resolve("c.-96.224.mcc"), byteArrayOf(9))
			Files.setLastModifiedTime(Files.write(path(".mca"), junk), FileTime.fromMillis(5000))
			assertEquals(1, convert(Format.ANVIL).first.converted)
			assertFalse(Files.exists(external))
			check(path(".mca"), good)
			convert(Format.LINEAR)
		}
		val names = listOf("r.-3.7.mca.conflict-5000-10", "r.-3.7.mca.conflict-5000-10-1")
		assertEquals((names + names.map { "$it.c.-96.224.mcc" }).toSet(), aside().keys.filter { ".mca" in it }.toSet())
	}

	@Test
	fun redundantTargetIsConvertedAgain() {
		val source = chunks(1 to "a", 2 to "b", 3 to "c")
		for (part in listOf(emptyMap(), chunks(1 to "a", 3 to "c"))) for (to in Format.entries) {
			next()
			write(path(to.extension), part)
			write(path(Format.entries.first { it != to }.extension), source)
			assertEquals(1, convert(to).first.converted)
			assertEquals(setOf("r.-3.7${to.extension}"), files(folder).keys)
			check(path(to.extension), source)
			assertTrue(aside().isEmpty())
		}
	}

	// The last conversion ended before it could delete the source, and the target may have got more chunks since.
	@Test
	fun finishedConversionOnlyDeletesTheSource() {
		for (more in listOf(emptyMap(), chunks(9 to "new"))) for (to in Format.entries) {
			next()
			val target = write(path(to.extension), chunks(1 to "a") + more)
			write(path(Format.entries.first { it != to }.extension), chunks(1 to "a"), seconds = 5)
			val before = Files.readAllBytes(target)
			assertEquals(1, convert(to).first.converted)
			assertEquals(setOf("${target.fileName}"), files(folder).keys)
			assertArrayEquals(before, Files.readAllBytes(target))
		}
	}

	// Also with as many chunks on both sides, and on every run.
	@Test
	fun differentFilesAreNeverTouched() {
		val pairs = listOf(chunks(1 to "a", 2 to "b") to chunks(1 to "a", 3 to "c"), chunks(1 to "a") to chunks(1 to "b"), chunks(1 to "a", 2 to "b", 3 to "c") to chunks(4 to "d"))
		for ((mca, linear) in pairs) for (to in Format.entries) {
			next()
			write(path(".mca"), mca)
			write(path(".linear"), linear)
			repeat(2) { assertTrue("missing from each other" in failed(to)) }
		}
		// The source cannot be read, and the target could be older.
		next()
		write(path(".linear"), chunks(1 to "a"))
		Files.write(path(".mca"), ByteArray(100))
		assertTrue("source unreadable" in failed(Format.LINEAR))
	}

	// A swap without its master is a second file of the region.
	@Test
	fun swapAloneFollowsTheSameRule() {
		buffered(".b_linear.swp")
		val chunks = bytes(path(".b_linear"))
		write(path(".mca"), chunks)
		assertEquals(1, convert(Format.LINEAR).first.converted)
		assertEquals(setOf("r.-3.7.linear"), files(folder).keys)
		next()
		buffered(".b_linear.swp")
		write(path(".mca"), chunks - 700 + chunks(700 to "older"))
		failed(Format.LINEAR)
		// Only in the swap: it is rescued first.
		next()
		buffered(".b_linear.swp")
		convert(Format.ANVIL)
		check(path(".mca"), chunks)
		// With no valid chunk it is of no use, but it stays.
		next()
		buffered(".b_linear.swp")
		val cut = Files.readAllBytes(path(".b_linear.swp")).copyOf(17_600)
		Files.write(path(".b_linear.swp"), cut)
		write(path(".mca"), chunks)
		assertEquals(1, convert(Format.LINEAR).first.converted)
		assertArrayEquals(cut, aside().values.single())
		check(path(".linear"), chunks)
	}

	@Test
	fun damagedSwapIsNeverDeleted() {
		buffered(".b_linear", ".b_linear.swp")
		damage(path(".b_linear.swp"))
		for (to in Format.entries) assertTrue("damaged chunks" in failed(to))
		// Beside the region that the server uses it only moves.
		val before = files(folder)
		write(path(".mca"), chunks(1 to "a"))
		assertEquals(1, convert(Format.LINEAR).first.converted)
		assertEquals(2, aside().size)
		for ((name, bytes) in before) assertTrue(aside().values.any { it.contentEquals(bytes) }, name)
		// Without a header it has nothing to convert, and the master has all there is.
		for (cut in listOf(0, 100)) {
			next()
			buffered(".b_linear")
			val master = bytes(path(".b_linear"))
			Files.write(path(".b_linear.swp"), ByteArray(cut))
			assertEquals(1, convert(Format.LINEAR).first.converted)
			assertEquals(cut, aside().values.single().size)
			check(path(".linear"), master)
		}
	}

	// Late: the file appears after the folder was prepared.
	@Test
	fun emptyBufferedFileIsSetAside() {
		for (to in Format.entries) for (late in listOf(false, true)) {
			fun begin() {
				next()
				if (late) Regions.prepare(folder)
			}
			fun corrupt() = files(folder).filterKeys { it.startsWith("r.-3.7.b_linear.corrupt-") }.values.single().size
			begin()
			Files.createFile(path(".b_linear"))
			convert(to).let { (summary, log) ->
				assertEquals(0 to 0, summary.converted to summary.failures.size)
				assertTrue(log.results.all { it.step == Step.SKIPPED })
			}
			assertEquals(1, files(folder).size, "no region without chunks takes its place")
			assertEquals(0, corrupt())
			// Another file has the region.
			begin()
			Files.createFile(path(".b_linear"))
			write(path(Format.entries.first { it != to }.extension), chunks(1 to "a", 2 to "b"))
			assertEquals(1, convert(to).first.converted)
			assertEquals(2, files(folder).size)
			assertEquals(0, corrupt())
			check(path(to.extension), chunks(1 to "a", 2 to "b"))
			// Its swap has the chunks.
			begin()
			buffered(".b_linear.swp")
			val chunks = bytes(path(".b_linear"))
			Files.createFile(path(".b_linear"))
			if (late) failed(to)
			else {
				convert(to)
				check(path(to.extension), chunks)
				assertEquals(0, corrupt())
			}
		}
	}

	// The server would not find NBT where a chunk of an .mca file begins with another envelope.
	@Test
	fun envelopeIsRemovedForAnvil() {
		val chunk = payload(1, 5000).also { it[0] = 10 }
		val body = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(chunk) } }.toByteArray()
		val stored = ByteBuffer.allocate(5 + body.size).putInt(body.size + 1).put(2).put(body).array()
		write(path(".linear"), mapOf(1 to stored))
		assertEquals(1, convert(Format.ANVIL).first.converted)
		check(path(".mca"), mapOf(1 to chunk))
		// Both files have the same chunk, so neither is in conflict with the other.
		write(path(".linear"), mapOf(1 to stored))
		assertEquals(1, convert(Format.ANVIL).first.converted)
		assertEquals(setOf("r.-3.7.mca"), files(folder).keys)
	}

	// The server saves the source before the new file is in the folder, or right after it.
	@Test
	fun changedSourceIsLeftForLater() {
		for (to in Format.entries) for (hidden in listOf(true, false)) {
			next()
			val old = source(to)
			fun change() {
				SafeFiles.step = {}
				assertEquals(!hidden, Files.exists(path(to.extension)))
				Files.write(old, Files.readAllBytes(old) + 1)
			}
			val log = object : Log() {
				override fun onFile(result: FileResult) {
					super.onFile(result)
					if (result.step == Step.VALIDATED) if (hidden) change() else SafeFiles.step = { if (it == "sync") change() }
				}
			}
			val before = Files.readAllBytes(old)
			assertEquals(0, convert(to, log = log).first.converted)
			assertEquals("attempt 1 deferred before delete: source changed during conversion, re-run to finish", log.last.detail)
			assertEquals(setOf("${old.fileName}"), files(folder).keys)
			assertArrayEquals(before + 1, Files.readAllBytes(old))
		}
		next()
		val v1 = copy(fixture("v1/r.-3.7.linear"), folder)
		val log = object : Log() {
			override fun onFile(result: FileResult) {
				super.onFile(result)
				if (result.step == Step.VALIDATED) Files.write(v1, byteArrayOf(1))
			}
		}
		convert(Format.LINEAR, log = log)
		assertEquals(Step.SKIPPED, log.last.step)
		assertArrayEquals(byteArrayOf(1), Files.readAllBytes(v1), "the same path")
	}

	@Test
	fun regionInUseIsLeftForLater() {
		write(path(".mca"), chunks(1 to "a"))
		Regions.hosted(path(".mca"))
		val before = all()
		assertTrue("opened by the server" in convert(Format.LINEAR).second.last.detail)
		same(before, all())
		next()
		write(path(".mca"), chunks(1 to "a"))
		val region = open(folder.resolve("r.0.0.linear")).also { it.write(1, payload(1)) }
		FolderFlush.of(folder).mark(region)
		assertTrue("recently written" in convert(Format.LINEAR).second.last.detail)
		region.close()
		assertEquals(1, convert(Format.LINEAR).first.converted)
	}

	// The server keeps a region open and clean while its file is converted, and saves chunks to it later.
	@Test
	fun openRegionFollowsItsFile() {
		for (to in Format.entries) {
			next()
			val old = source(to)
			val expected = bytes(old).toMutableMap()
			val region = open(old)
			assertEquals(1, convert(to).first.converted)
			for ((i, text) in listOf(5 to "new", 5 to "newer", 0 to "")) {
				region.write(ChunkKey.of(old, i), ByteBuffer.wrap(text.toByteArray()))
				region.flush()
				if (text.isEmpty()) expected.remove(i) else expected[i] = text.toByteArray()
				assertEquals(setOf("r.-3.7${to.extension}"), files(folder).keys)
				check(path(to.extension), expected)
			}
			region.close()
		}
	}

	// The conversion checked the folder before the write, and ends before the new file of the save gets its name.
	@Test
	fun saveNeverBringsAConvertedFileBack() {
		LinearRegion.marker = LinearRegion.Marker {}
		for (to in Format.entries) {
			next()
			val old = source(to)
			val expected = bytes(old) + chunks(5 to "new")
			Regions.prepare(folder)
			val region = open(old)
			region.write(5, "new".toByteArray())
			SafeFiles.step = { if (it == "move") { SafeFiles.step = {}; assertEquals(1, convert(to).first.converted) } }
			assertThrows(IOException::class.java) { region.flush() }
			assertTrue(region.isDirty())
			region.flush()
			assertEquals(setOf("r.-3.7${to.extension}"), files(folder).keys)
			check(path(to.extension), expected)
		}
	}

	// The header says that the chunk is there, but the server cannot read it.
	@Test
	fun anvilWithADamagedChunkIsCopiedAside() {
		write(path(".mca"), chunks(1 to "a", 2 to "b"))
		RandomAccessFile(path(".mca").toFile(), "rw").use { it.seek(8192); it.writeInt(-1) }
		val before = Files.readAllBytes(path(".mca"))
		assertEquals(1, convert(Format.LINEAR).first.converted)
		check(path(".linear"), chunks(2 to "b"))
		assertArrayEquals(before, aside().values.single())
	}

	// B7, and what a crash leaves: an error at any step, and another run after it.
	@Test
	fun failureAtEveryStepLosesNothing() {
		val chunks = chunks(1 to "a", 2 to "b")
		for (to in Format.entries) for (step in listOf("open", "write", "force", "move")) for (error in listOf({ IOException("test") }, { OutOfMemoryError("test") })) {
			if (to == Format.ANVIL && step != "move") continue // the server code writes it
			next()
			write(path(if (to == Format.ANVIL) ".linear" else ".mca"), chunks)
			var retries = 0
			val log = object : Log() {
				override fun onRetry(source: Path, attempt: Int, reason: String) {
					retries = attempt
				}
			}
			val before = all()
			SafeFiles.step = { if (it == step) throw error() }
			val (summary, _) = convert(to, log = log)
			SafeFiles.step = {}
			if (to == Format.LINEAR) {
				assertEquals(1, summary.failures.size, step)
				assertEquals(2, retries)
				same(before, all())
			}
			convert(to)
			assertEquals(setOf("r.-3.7${to.extension}"), files(folder).keys)
			check(path(to.extension), chunks)
		}
	}

	@Test
	fun leftoversOfAKilledRunAreRemoved() {
		write(path(".mca"), chunks(1 to "a"))
		Files.write(Files.createDirectories(folder.resolveSibling("new_region")).resolve("r.-3.7.linear"), ByteArray(50))
		Files.write(path(".linear.tmp"), ByteArray(50))
		convert(Format.LINEAR)
		assertEquals(setOf("region/r.-3.7.linear"), all().keys)
	}

	// B8 and B9.
	@Test
	fun cancelStopsBeforeTheNextFile() {
		for (threads in listOf(1, 3)) {
			next()
			repeat(20) { write(path(".mca", "r.$it.0"), chunks(1 to "a")) }
			val together = CountDownLatch(threads)
			val log = object : Log() {
				override fun proceed(): Boolean {
					if (results.isEmpty()) {
						together.countDown()
						assertTrue(together.await(60, TimeUnit.SECONDS), "$threads files at once")
					}
					return results.isEmpty()
				}
			}
			val (summary, _) = convert(Format.LINEAR, log = log, threads = threads)
			assertTrue(summary.cancelled)
			assertTrue(summary.converted in 1..threads, "${summary.converted}")
			assertEquals(20, files(folder).size)
			assertEquals(summary.converted, files(folder).keys.count { it.endsWith(".linear") })
			assertEquals(20 - summary.converted, convert(Format.LINEAR, threads = 9).first.converted)
		}
	}

	@Test
	fun folderHasOneConversionAtATime() {
		val other = Files.createDirectories(folder.resolveSibling("poi"))
		Converter(listOf(folder), From.AUTO, Format.LINEAR, 6, 1, Log()).use {
			val e = assertThrows(IOException::class.java) { Converter(listOf(other, folder), From.AUTO, Format.ANVIL, 6, 1, Log()) }
			assertEquals("conversion already running for $folder", e.message)
			Converter(listOf(other), From.AUTO, Format.LINEAR, 6, 1, Log()).close()
		}
		Converter(listOf(other, folder), From.AUTO, Format.LINEAR, 6, 1, Log()).close()
	}

	@Test
	fun listTakesOnlyWhatWasAskedFor() {
		for (name in listOf("v1", "v2-g8", "v3-g8", "pumpkin-g2")) Files.copy(Golden.root.resolve("$name/r.-3.7.linear"), folder.resolve("r.${name.hashCode() % 90}.0.linear"))
		val pumpkin = folder.resolve("r.${"pumpkin-g2".hashCode() % 90}.0.linear")
		Files.delete(pumpkin)
		Files.copy(Golden.root.resolve("pumpkin-g2/r.-3.7.linear"), path(".linear"))
		write(path(".mca", "r.0.0"), chunks(1 to "a"))
		Files.write(path(".linear", "r.1.0"), ByteArray(10))
		Files.write(path(".mca", "r.99999999999.0"), ByteArray(10))
		val before = all()
		fun taken(from: From, to: Format) = FolderScan.list(folder, from, to).filter { it.skip == null }.map { "${it.source.fileName}" }.toSet()
		val v1 = "r.${"v1".hashCode() % 90}.0.linear"
		val v2 = "r.${"v2-g8".hashCode() % 90}.0.linear"
		val v3 = "r.${"v3-g8".hashCode() % 90}.0.linear"
		val broken = "r.1.0.linear"
		assertEquals(setOf(v1, v2, broken, "r.0.0.mca"), taken(From.AUTO, Format.LINEAR))
		assertEquals(setOf(v1, v2, v3, broken), taken(From.AUTO, Format.ANVIL))
		assertEquals(setOf(v1, v2, broken, "r.-3.7.linear"), taken(From.LINEAR, Format.LINEAR))
		assertEquals(setOf(v1, broken), taken(From.V1, Format.LINEAR))
		assertEquals(setOf("r.-3.7.linear", broken), taken(From.PUMPKIN, Format.ANVIL))
		assertEquals(setOf("r.0.0.mca"), taken(From.STARTUP, Format.LINEAR))
		assertTrue(FolderScan.list(folder, From.AUTO, Format.LINEAR).any { "--from pumpkin" in it.skip.orEmpty() })
		same(before, all())
	}

	@Test
	fun startupConvertsOrStopsTheServer() {
		for (name in listOf("region", "poi")) write(Files.createDirectories(folder.resolveSibling(name)).resolve("r.0.0.mca"), chunks(1 to "a"))
		val entities = Files.createDirectories(folder.resolveSibling("entities"))
		val old = Files.copy(Golden.root.resolve("v1/r.-3.7.linear"), entities.resolve("r.-3.7.linear")) // nothing to do in this folder
		val bytes = Files.readAllBytes(old)
		val text = (0 until 9000).joinToString { "${it * it % 977}" }
		write(folder.resolve("r.5.5.mca"), chunks(1 to text))
		Config.world(folder.parent, WorldValues("LINEAR", 1, null))
		assertEquals(3, StartupConvert.run(folder.parent))
		val files = listOf(1, 6).map { level -> root.resolve("r.5.$level.linear").let { path -> LinearRegion(path, level).use { it.put(ChunkKey.of(path, 1), ChunkBuffer.pack(ByteBuffer.wrap(text.toByteArray())), 1001) }; Files.readAllBytes(path).asList() } }
		assertTrue(files[0] != files[1], "the levels can be told apart")
		assertEquals(files[0], Files.readAllBytes(folder.resolve("r.5.5.linear")).asList(), "the level of the dimension")
		Files.delete(folder.resolve("r.5.5.linear"))
		assertEquals(setOf("region/r.0.0.linear", "poi/r.0.0.linear", "entities/r.-3.7.linear"), all().keys)
		assertArrayEquals(bytes, Files.readAllBytes(old))
		Files.write(entities.resolve("r.1.1.mca"), ByteArray(9000) { 1 })
		assertEquals(-1, StartupConvert.run(folder.parent))
		assertEquals(0, StartupConvert.run(folder.resolve("missing")))
	}
}
