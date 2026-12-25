package io.linearmc

import io.linearmc.layout.Golden
import io.linearmc.layout.Layout
import io.linearmc.layout.LayoutReader
import io.linearmc.layout.MAGIC
import io.linearmc.region.ChunkBuffer
import io.linearmc.region.Packed
import io.linearmc.region.Regions
import io.linearmc.region.bytes
import io.linearmc.region.key
import io.linearmc.region.open
import io.linearmc.region.write
import io.linearmc.save.SaveBarrier
import io.linearmc.save.SaveLease
import io.linearmc.save.SaveResult
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import net.linear.AbstractRegionFile
import net.linear.BufferedLinearRegionFile
import net.linear.LinearFlushCoordinator
import net.linear.LinearImplementation
import net.linear.LinearRegionFile
import net.linear.buffered.BufferedMaster
import net.linear.buffered.BufferedSwapFile
import net.linear.compression.Lz4SlotCodec
import net.linear.save.SaveAllBarrier
import net.linear.save.SaveOffLease
import net.linear.versions.ChunkSlotTable
import net.linear.versions.RegionFormatDetector
import net.linear.versions.Version
import net.linear.versions.VersionWriteParams
import net.linear.versions.codecs.PumpkinLinear
import net.linear.versions.codecs.V1Linear
import net.linear.versions.codecs.V2Linear
import net.linear.versions.codecs.V3Linear
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/*
 * The Java core against this one, on regions made from fixed seeds. Temporary: it is deleted together with linear-core.
 * Expected differences, none of which these comparisons may hide:
 * - B2: a swap chunk with a bad hash. Java serves it, this core serves the master copy. See expectedDifferences.
 * - A swap chunk older than the one in the master. Java serves it, this core does not. See SwapReaderTest.
 * - B3: a swap without its master. Java does not find the region, this core makes it a `.linear` file. See expectedDifferences.
 * - Time of a position without a chunk: V1 keeps it and V3 drops it when its whole bucket is empty. Not compared.
 * - Java refuses the V3 file that it writes itself for an empty region with grid 1: it has 30 bytes and Java wants 40.
 * - B1 and B10 are about conversion and get their cases in step C6.
 */
class ReferenceTest {
	@TempDir
	lateinit var root: Path

	private val codecs = mapOf(Layout.V1 to V1Linear.shared(), Layout.V2 to V2Linear.shared(), Layout.V3 to V3Linear.shared(), Layout.PUMPKIN to PumpkinLinear.shared())

	private class Chunk(val time: Int, val data: ByteArray)

	private class Sample(val seed: Int) {
		val random = Random(seed)
		val x = random.nextInt(-100, 100)
		val z = random.nextInt(-100, 100)
		var grid = 1 shl random.nextInt(6)
		val chunks = List(intArrayOf(0, 1, 5, 60, 400, 1024)[random.nextInt(6)]) { random.nextInt(1024) }
			.associateWith { Chunk(1_600_000_000 + random.nextInt(100_000_000), data(random)) }
	}

	init {
		LinearFlushCoordinator.`linear$setFlushFrequencySupplier` { 1_000_000 } // no flush except the ones asked for here
	}

	@AfterEach
	fun stop() = LinearFlushCoordinator.evictAll()

	@Test
	fun javaWritesKotlinReads() {
		var chunks = 0
		forEach { sample, folder ->
			for (layout in Layout.entries) {
				val region = open(javaWrite(sample, layout, Files.createDirectory(folder.resolve("$layout"))))
				for (index in 0 until 1024) {
					val expected = sample.chunks[index]
					assertArrayEquals(expected?.data, region.bytes(index), "seed ${sample.seed} $layout $index")
					if (expected != null) assertEquals(expected.time, region.seconds(key(index)), "seed ${sample.seed} $layout $index")
				}
				chunks += sample.chunks.size
			}
		}
		println("Reference: Java to Kotlin, $chunks chunks in ${SEEDS * Layout.entries.size} regions, 0 differences")
	}

	@Test
	fun kotlinWritesJavaReads() {
		var chunks = 0
		forEach { sample, folder ->
			val path = folder.resolve("r.${sample.x}.${sample.z}.linear")
			open(path).use { region -> for ((index, chunk) in sample.chunks) region.put(key(index), packed(chunk.data), chunk.time) }
			if (sample.chunks.isEmpty()) return@forEach
			val table = javaParse(Files.readAllBytes(path), sample)
			LinearRegionFile(path, 6).use { region ->
				for (index in 0 until 1024) {
					val expected = sample.chunks[index]
					assertArrayEquals(expected?.data, region.bytes(index), "seed ${sample.seed} $index")
					if (expected != null) assertEquals(expected.time, table.timestamps[index], "seed ${sample.seed} $index")
				}
			}
			chunks += sample.chunks.size
		}
		println("Reference: Kotlin to Java, $chunks chunks in $SEEDS regions, 0 differences")
	}

	@Test
	fun sameOperationsSameState() {
		var operations = 0
		forEach { sample, folder ->
			val random = sample.random
			if (sample.chunks.isEmpty()) sample.grid = 8 // Java cannot open its own empty V3 file with grid 1
			val layout = Layout.entries[sample.seed % 5]
			val format = LinearImplementation.entries.filter { it.name.startsWith("V") }.random(random)
			val javaPath = javaWrite(sample, layout, Files.createDirectory(folder.resolve("java")))
			val path = javaWrite(sample, layout, Files.createDirectory(folder.resolve("kotlin")))
			fun openJava(): AbstractRegionFile = if (layout == Layout.B_LINEAR) BufferedLinearRegionFile(javaPath, 6) else LinearRegionFile(javaPath, 6, format, 8)
			var java = openJava()
			var kotlin = open(path)
			val touched = HashSet<Int>()
			val started = System.currentTimeMillis() / 1000
			repeat(random.nextInt(5, 60)) {
				val index = random.nextInt(1024)
				when (random.nextInt(12)) {
					0 -> { java.flush(); kotlin.flush() }
					1 -> { java.close(); kotlin.close(); java = openJava(); kotlin = open(Regions.find(path.parent, sample.x, sample.z) ?: path) }
					2, 3 -> { java.write(key(index), ByteBuffer.allocate(0)); kotlin.write(index, ByteArray(0)); touched += index }
					4 -> assertEquals(java.hasChunk(key(index)), kotlin.has(key(index)))
					5 -> assertArrayEquals(java.bytes(index), kotlin.bytes(index))
					else -> data(random).let { java.write(key(index), ByteBuffer.wrap(it)); kotlin.write(index, it); touched += index }
				}
				operations++
			}
			java.close()
			kotlin.close()
			val file = Regions.find(path.parent, sample.x, sample.z)
			java = openJava()
			val javaCopy = open(javaPath) // reads the times, which Java does not show
			kotlin = open(file ?: path)
			for (index in 0 until 1024) {
				val expected = java.bytes(index)
				assertArrayEquals(expected, kotlin.bytes(index), "seed ${sample.seed} $layout $index")
				if (expected == null) continue
				val time = kotlin.seconds(key(index))
				if (index in touched) assertTrue(time - started in 0..120) else assertEquals(sample.chunks.getValue(index).time, time)
				assertTrue(time - javaCopy.seconds(key(index)) in -5..5, "seed ${sample.seed} $layout time of $index")
			}
			java.close()
		}
		println("Reference: $operations operations on $SEEDS regions, 0 differences")
	}

	@Test
	fun damagedFileThatJavaRefusesIsRefused() {
		var refused = 0
		var stricter = 0
		var files = 0
		forEach { sample, folder ->
			for (layout in Layout.entries) {
				val path = javaWrite(sample, layout, Files.createDirectory(folder.resolve("$layout")))
				if (!Files.exists(path)) continue // B_LINEAR leaves no file for an empty region
				val file = Files.readAllBytes(path)
				repeat(if (layout == Layout.B_LINEAR) 2 else 8) {
					val at = sample.random.nextInt(file.size)
					val copy = file.clone().also { it[at] = (it[at].toInt() xor (1 shl sample.random.nextInt(8))).toByte() }
					val where = "seed ${sample.seed} $layout byte $at of ${file.size}"
					val java = attempt { if (layout == Layout.B_LINEAR) javaBuffered(copy, path) else javaParse(copy, sample).let { table -> Array(1024) { bytes(table, it) } } }
					val kotlin = attempt {
						if (layout == Layout.B_LINEAR) open(path.also { Files.write(it, copy) }).let { region -> Array(1024) { region.bytes(it) } }
						else Golden.open(LayoutReader.parse(copy, sample.x, sample.z)).let { image -> Array(1024) { image.chunks[it]?.unpack() } }
					}
					files++
					if (java == null) {
						refused++
						assertNull(kotlin, "only Java refuses $where")
					} else if (kotlin == null) stricter++
					else for (index in 0 until 1024) assertArrayEquals(java[index], kotlin[index], "$where, chunk $index")
				}
			}
		}
		println("Reference: $files damaged files, $refused refused by both, $stricter only by Kotlin, 0 only by Java")
	}

	@Test
	fun expectedDifferences() {
		val fixture = Golden.bytes("blinear-master-swap/r.-3.7.b_linear.swp")
		val master = Golden.bytes("blinear-master-swap/r.-3.7.b_linear")
		val entry = ByteBuffer.wrap(fixture, 21, 16)
		fixture[(entry.getLong() + entry.getLong()).toInt() - 2]++ // the last bytes of the payload of chunk 0
		fun write(folder: String, master: ByteArray?): Path {
			val path = Files.createDirectory(root.resolve(folder)).resolve("r.-3.7.b_linear")
			if (master != null) Files.write(path, master)
			Files.write(path.resolveSibling("r.-3.7.b_linear.swp"), fixture)
			return path
		}
		val expected = open(Golden.root.resolve("blinear-master/r.-3.7.b_linear")).bytes(0)
		assertArrayEquals(expected, open(write("b2", master)).bytes(0))
		BufferedLinearRegionFile(write("b2-java", master), 6).use { assertFalse(expected.contentEquals(attempt { it.bytes(0) }), "B2: Java does not use the master copy") }
		val lone = write("b3", null).parent
		assertNull(net.linear.probe.LinearStorageProbe.probeExisting(lone, -3, 7), "B3: Java does not find it")
		Regions.prepare(lone)
		assertTrue(open(Regions.find(lone, -3, 7)!!).has(key(700)))
	}

	// Both write the marker of the same save-all, one after the other in the same level folder, so each one also reads the id of the other.
	@Test
	fun sameMarkerAndMessages() {
		val time = Regex("\\d{13}")
		SaveBarrier.last = 0
		SaveAllBarrier.resetIdsForTests()
		val marker = SaveAllBarrier.markerPath(root)
		for (round in 0 until 6) {
			val (regions, failed) = Random(round).run { nextInt(5) to nextInt(3) }
			val java = CompletableFuture<SaveAllBarrier.Result>()
			SaveAllBarrier.begin(root, true).run {
				repeat(regions) { taskQueued(); claimRegion(null); taskDone() }
				repeat(failed) { regionFailed() }
				seal(java::complete)
			}
			val javaText = java.get(60, TimeUnit.SECONDS).toJson()
			assertEquals(javaText, Files.readString(marker))
			val kotlin = CompletableFuture<SaveResult>()
			SaveBarrier.begin(root, true, null, SaveAllBarrier.DEFAULT_WAIT_MILLIS).run {
				repeat(regions) { queue(); claim(null); done() }
				repeat(failed) { fail() }
				seal(kotlin::complete)
			}
			val result = kotlin.get(60, TimeUnit.SECONDS)
			val text = Files.readString(marker)
			assertEquals(java.get().id + 1, result.id)
			assertEquals(javaText.replace(time, "T").replace("\"id\":${java.get().id}", "\"id\":${result.id}"), text.replace(time, "T"))
			assertEquals(SaveAllBarrier.Result(result.id, result.startMillis, result.endMillis, regions, failed, true, true).run { toJson() to summary() }, text to result.summary())
		}
		assertEquals(SaveAllBarrier.DEFAULT_WAIT_MILLIS, SaveBarrier.WAIT_MILLIS)
		assertEquals(SaveOffLease.releaseMessage(120), SaveLease.message(120))
		println("Reference: 12 save-all markers, 0 differences")
	}

	private fun forEach(action: (Sample, Path) -> Unit) {
		for (seed in 1..SEEDS) {
			val folder = Files.createDirectory(root.resolve("$seed"))
			action(Sample(seed), folder)
			folder.toFile().deleteRecursively()
		}
	}

	private fun packed(data: ByteArray) = ChunkBuffer.pack(ByteBuffer.wrap(data))

	private fun AbstractRegionFile.bytes(index: Int): ByteArray? = getChunkDataInputStream(key(index))?.use { it.readAllBytes() }

	private fun bytes(table: ChunkSlotTable, index: Int): ByteArray? {
		val lz4 = table.lz4Payloads[index]?.duplicate() ?: return null
		return Packed(ByteArray(lz4.remaining()).also { lz4.get(it) }, table.uncompressedSize[index]).unpack()
	}

	private fun <T> attempt(action: () -> T): T? = try {
		action()
	} catch (_: IOException) {
		null
	}

	private fun javaParse(file: ByteArray, sample: Sample): ChunkSlotTable {
		val raw = ByteBuffer.allocateDirect(file.size).put(file).flip()
		if (raw.getLong(0) != MAGIC) throw IOException("magic")
		val codec: Version = codecs.getValue(Layout.valueOf(RegionFormatDetector.shared().detect(raw, sample.x, sample.z).name))
		return ChunkSlotTable().also { codec.parse(raw, it) }
	}

	private fun javaBuffered(file: ByteArray, path: Path): Array<ByteArray?> {
		Files.deleteIfExists(path.resolveSibling("${path.fileName}.swp"))
		Files.write(path, file)
		return BufferedLinearRegionFile(path, 6).use { region -> Array(1024) { region.bytes(it) } }.also { Files.deleteIfExists(path.resolveSibling("${path.fileName}.swp")) }
	}

	// Writes the sample with the Java core, times included, and returns the path of the region.
	private fun javaWrite(sample: Sample, layout: Layout, folder: Path): Path {
		if (layout == Layout.B_LINEAR) return javaWriteBuffered(sample, folder.resolve("r.${sample.x}.${sample.z}.b_linear"))
		val table = ChunkSlotTable()
		for ((index, chunk) in sample.chunks) {
			table.lz4Payloads[index] = Lz4SlotCodec.pack(ByteBuffer.wrap(chunk.data))
			table.uncompressedSize[index] = chunk.data.size
			table.timestamps[index] = chunk.time
		}
		for (index in 0 until 1024 step 13) if (index !in sample.chunks) table.timestamps[index] = 1_500_000_000 + index
		val newest = sample.chunks.values.maxOfOrNull { it.time.toLong() } ?: 0
		val image = codecs.getValue(layout).flush(table, VersionWriteParams(6, sample.grid, sample.x, sample.z, newest, 0, 0))
		return Files.write(folder.resolve("r.${sample.x}.${sample.z}.linear"), ByteArray(image.remaining()).also { image.get(it) })
	}

	// Java stamps every write with the clock, so the chunks go in as a swap with their own times. Half of the regions keep it.
	private fun javaWriteBuffered(sample: Sample, path: Path): Path {
		val swap = path.resolveSibling("${path.fileName}.swp")
		if (sample.chunks.isEmpty()) return path
		val offsets = LongArray(1024)
		val lengths = LongArray(1024)
		var end = BufferedSwapFile.SWAP_HEADER_SIZE.toLong()
		FileChannel.open(swap, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
			for ((index, chunk) in sample.chunks) {
				val sector = BufferedMaster.lz4Outer(BufferedMaster.encodeInner(chunk.data, chunk.time * 1000L + index % 1000, BufferedSwapFile.DEFAULT_SEED))
				channel.write(ByteBuffer.wrap(sector), end)
				offsets[index] = end
				lengths[index] = sector.size.toLong()
				end += sector.size
			}
			BufferedSwapFile.writeSwapHeadersLocked(channel, end, BufferedSwapFile.DEFAULT_SEED, offsets, lengths, BooleanArray(1024) { it in sample.chunks }, true)
		}
		val copy = Files.readAllBytes(swap)
		BufferedLinearRegionFile(path, 6).use { it.flush() }
		if (sample.seed % 2 == 0) Files.write(swap, copy)
		return path
	}

	private companion object {
		const val SEEDS = 200

		fun data(random: Random): ByteArray {
			val size = if (random.nextInt(100) == 0) 70_000 else random.nextInt(1, 3000)
			val noise = random.nextInt(1, size + 1) // the rest repeats, so it compresses
			return ByteArray(size).also { data -> random.nextBytes(data, 0, noise); for (i in noise until size) data[i] = data[i - noise] }
		}
	}
}
