package io.linearmc.layout

import com.github.luben.zstd.Zstd
import io.linearmc.region.SMALL
import io.linearmc.region.allocated
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import net.jpountz.lz4.LZ4Factory
import net.jpountz.xxhash.XXHashFactory
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// One test per row of the B_LINEAR case table. The swap has chunks 0, 2, 190 and 700; the master has 0 and 190 but not 2 and 700.
class SwapReaderTest {
	@TempDir
	lateinit var folder: Path

	private val master = Golden.bytes("blinear-master-swap/r.-3.7.b_linear")
	private val swap = Golden.bytes("blinear-master-swap/r.-3.7.b_linear.swp")
	private val old = Golden.contents.getValue("sparse")
	private val new = Golden.contents.getValue("sparse-swap")
	private val slots = new.keys

	@Test
	fun goodMasterWithoutSwap() = check(old, read(master, null))

	@Test
	fun goodMasterWithUnreadableSwap() {
		check(old, read(master, swap.copyOf(17_000)))
		check(old, read(master, ByteArray(0)))
		check(old, read(master, flip(swap, 0)))
		check(old, read(master, flip(swap, 8)))
	}

	@Test
	fun validSectorWins() = check(old + new, read(master, swap))

	@Test
	fun damagedSectorUsesMaster() {
		for (i in listOf(0, 190)) check(old + new + (i to old.getValue(i)), read(master, damage(i)))
		for (i in listOf(2, 700)) read(master, damage(i)).let {
			check(old + new - i, it)
			assertEquals(listOf(i), it!!.lost.indices.filter { slot -> it.lost[slot] })
		}
		check(old, read(master, damage(*slots.toIntArray())))
	}

	@Test
	fun wrongSectorBoundsUseMaster() {
		for (at in longArrayOf(-1, 5, swap.size - 3L, Long.MAX_VALUE)) check(old + new + (0 to old.getValue(0)), read(master, edit(0, at, null)))
		for (size in longArrayOf(-1, 0, 4, Long.MAX_VALUE)) check(old + new + (0 to old.getValue(0)), read(master, edit(0, null, size)))
	}

	@Test
	fun claimedSizeIsNotAllocated() {
		val at = ByteBuffer.wrap(swap).getLong(21).toInt()
		for (length in listOf(-1, 0, 15, MAX_CHUNK, MAX_CHUNK + 16, MAX_CHUNK + 17, Int.MAX_VALUE)) {
			val copy = swap.clone().also { ByteBuffer.wrap(it).putInt(at, length) }
			assertTrue(allocated { check(old + new + (0 to old.getValue(0)), read(master, copy)) } < SMALL, "sector of $length")
		}
		for (length in listOf(-1, 15, MAX_CHUNK, MAX_CHUNK + 17, Int.MAX_VALUE)) {
			val copy = master.copyOf(18) + Zstd.compress(ByteArray(8192).also { ByteBuffer.wrap(it).putInt(length) })
			assertTrue(allocated { assertThrows(IOException::class.java) { read(copy, null) } } < 16 * SMALL, "master chunk of $length")
		}
	}

	// A swap left by an older run must not bring back chunks that the master has newer.
	@Test
	fun olderSectorDoesNotWin() {
		val image = read(
			masterOf(mapOf(0 to Sector("new", 2000), 1 to Sector("master", 1000), 3 to Sector("alone", 7))),
			swapOf(mapOf(0 to Sector("old", 1999), 1 to Sector("tie", 1000), 2 to Sector("only here", 5))),
		)!!
		assertEquals(listOf("new", "tie", "only here", "alone"), texts(image))
		assertFalse(image.damaged)
	}

	// An interrupted compaction left the chunk of another position where the table says that this one is.
	@Test
	fun sectorOfAnotherPositionDoesNotWin() {
		val a = Sector("a", 1)
		val b = Sector("b", 2)
		val image = read(masterOf(mapOf(0 to a, 1 to b)), swapOf(mapOf(0 to b, 2 to a)))!!
		assertEquals(listOf("a", "b", null, null), texts(image))
		assertTrue(image.damaged && image.lost[2] && !image.lost[0])
		// Two positions can really have equal chunks. Then the swap has both.
		assertEquals(listOf("a", "b", "b", null), texts(read(masterOf(mapOf(0 to a, 1 to b)), swapOf(mapOf(1 to b, 2 to b)))!!))
		// Two entries at one sector are not two equal chunks.
		val shared = swapOf(mapOf(0 to b, 1 to b)).also { it.copyInto(it, 21, 21 + 17, 21 + 2 * 17) }
		assertEquals(listOf("a", "b", null, null), texts(read(masterOf(mapOf(0 to a, 1 to b)), shared)!!))
	}

	// A changed seed makes every swap hash fail, but the master at rest does not depend on it.
	@Test
	fun damagedSeedKeepsMaster() = check(old, read(master, flip(swap, 12)))

	@Test
	fun emptySlotKeepsMaster() {
		val copy = swap.clone()
		copy[21 + 190 * 17 + 16] = 0
		check(old + new + (190 to old.getValue(190)), read(master, copy))
	}

	@Test
	fun unreadableMasterServesSwap() {
		for (bad in listOf(flip(master, 0), flip(master, 8), flip(master, master.size / 2), master.copyOf(master.size / 2), ByteArray(0))) {
			val image = read(bad, swap)!!
			assertNotNull(image.broken)
			Golden.compare("swap", image, new)
			Golden.compare("damaged swap", read(bad, damage(0, 2, 190))!!, new.filterKeys { it == 700 })
		}
	}

	@Test
	fun unreadableMasterWithoutValidSector() {
		for (other in listOf(null, damage(*slots.toIntArray()), swap.copyOf(100))) {
			assertThrows(IOException::class.java) { read(flip(master, master.size / 2), other) }
		}
	}

	@Test
	fun missingMasterServesSwap() = check(new, read(null, swap))

	@Test
	fun missingMasterWithoutValidSector() {
		for (other in listOf(null, damage(*slots.toIntArray()), swap.copyOf(100))) assertNull(read(null, other))
	}

	private fun check(expected: Map<Int, Golden.Chunk>, image: RegionImage?) {
		assertNull(image!!.broken)
		Golden.compare("region", image, expected)
	}

	// Reads the pair and requires that the folder did not change.
	private fun read(master: ByteArray?, swap: ByteArray?): RegionImage? {
		val path = folder.resolve("r.-3.7.b_linear")
		val files = mapOf(path to master, folder.resolve("r.-3.7.b_linear.swp") to swap)
		for ((file, bytes) in files) if (bytes == null) Files.deleteIfExists(file) else Files.write(file, bytes)
		try {
			return SwapReader.read(path)
		} finally {
			assertEquals(files.values.count { it != null }.toLong(), Files.list(folder).use { it.count() })
			for ((file, bytes) in files) if (bytes != null) assertArrayEquals(bytes, Files.readAllBytes(file))
		}
	}

	private class Sector(val text: String, val millis: Long) {
		fun envelope(): ByteArray {
			val hash = XXHashFactory.fastestInstance().hash32().hash(text.toByteArray(), 0, text.length, 0x0721)
			return ByteBuffer.allocate(16 + text.length).putInt(text.length).putLong(millis).putInt(hash).put(text.toByteArray()).array()
		}
	}

	private fun masterOf(chunks: Map<Int, Sector>): ByteArray {
		val body = ByteArrayOutputStream()
		DataOutputStream(body).use { for (i in 0 until 1024) chunks[i]?.envelope().let { sector -> it.writeInt(sector?.size ?: 0); it.write(sector ?: ByteArray(0)) } }
		return master.copyOf(18) + Zstd.compress(body.toByteArray())
	}

	private fun swapOf(chunks: Map<Int, Sector>): ByteArray {
		var file = swap.copyOf(21) + ByteArray(1024 * 17)
		for ((i, chunk) in chunks) {
			val envelope = chunk.envelope()
			val sector = ByteBuffer.allocate(4).putInt(envelope.size).array() + LZ4Factory.fastestInstance().fastCompressor().compress(envelope)
			ByteBuffer.wrap(file, 21 + i * 17, 17).putLong(file.size.toLong()).putLong(sector.size.toLong()).put(1)
			file += sector
		}
		return file
	}

	private fun texts(image: RegionImage) = List(4) { i -> image.chunks[i]?.let { Golden.payload(image, i).decodeToString() } }

	// Changes one payload byte of each sector.
	// The last bytes of an LZ4 block are always literals, so the block stays valid and only the hash fails.
	private fun damage(vararg slots: Int): ByteArray {
		var copy = swap
		for (slot in slots) {
			val entry = ByteBuffer.wrap(swap, 21 + slot * 17, 16)
			copy = flip(copy, (entry.getLong() + entry.getLong()).toInt() - 2)
		}
		return copy
	}

	private fun edit(slot: Int, at: Long?, size: Long?): ByteArray {
		val copy = ByteBuffer.wrap(swap.clone())
		if (at != null) copy.putLong(21 + slot * 17, at)
		if (size != null) copy.putLong(21 + slot * 17 + 8, size)
		return copy.array()
	}

	private fun flip(source: ByteArray, at: Int) = source.clone().also { it[at] = (it[at].toInt() xor 1).toByte() }
}
