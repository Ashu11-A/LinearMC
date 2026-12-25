package io.linearmc.region

import io.linearmc.layout.Golden
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import net.jpountz.lz4.LZ4BlockOutputStream
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// Random damage from fixed seeds. What is read is right or an IOException, never another chunk and never nothing where a chunk was.
class DamageTest {
	@TempDir
	lateinit var root: Path

	private val encoders = listOf<(OutputStream) -> OutputStream>(::GZIPOutputStream, ::DeflaterOutputStream, { it }, { LZ4BlockOutputStream(it) })
	private var folders = 0

	@BeforeEach
	fun quiet() {
		LinearRegion.marker = LinearRegion.Marker {}
	}

	@AfterEach
	fun restore() = resetGlobals()

	@Test
	fun damagedFile() {
		for (name in listOf("v1/r.-3.7.linear", "v1/r.12.-5.linear", "v2-g8/r.-3.7.linear", "v3-g8/r.-3.7.linear", "v3-g8/r.12.-5.linear", "pumpkin-g2/r.-3.7.linear", "blinear-master/r.-3.7.b_linear")) {
			val file = Golden.bytes(name)
			val expected = fixture(name).chunks.mapValues { setOf(it.value.sha) }
			val random = Random(name.hashCode())
			var refused = 0
			repeat(80) { round ->
				val copy = damage(file, random, 0)
				if (read(name.substringAfter('/'), copy, null) { region -> for (i in 0 until 1024) region.check(i, expected, "$name, round $round") } == null) refused++
			}
			assertTrue(refused > 40, "$name: $refused refused")
		}
	}

	// There are chunks of every kind: only in the master, only in the swap, and in both.
	@Test
	fun damagedSwap() {
		val old = Golden.contents.getValue("sparse")
		val new = Golden.contents.getValue("sparse-swap")
		val master = Golden.bytes("blinear-master-swap/r.-3.7.b_linear")
		val swap = Golden.bytes("blinear-master-swap/r.-3.7.b_linear.swp")
		val either = (old.keys + new.keys).associateWith { i -> setOfNotNull(old[i]?.sha, new[i]?.sha) }
		val sectors = new.keys.associateWith { i -> ByteBuffer.wrap(swap, 21 + i * 17, 16).run { getLong().toInt().let { it until it + getLong().toInt() } } }
		val random = Random(7)
		var damaged = 0
		repeat(150) { round ->
			// In the sectors, every chunk whose sector is intact is still the one of the swap.
			var copy = damage(swap, random, SWAP_HEADER)
			read("r.-3.7.b_linear", master, copy) { region ->
				for (i in 0 until 1024) {
					val sector = sectors[i]
					val intact = sector == null || sector.last < copy.size && sector.all { swap[it] == copy[it] }
					if (!intact) damaged++
					region.check(i, if (intact && sector != null) mapOf(i to setOf(new.getValue(i).sha)) else either, "sectors, round $round")
				}
			} ?: error("a damaged swap must not hide its master, round $round")
			// The table has no hash. Only where its entry was damaged, a chunk that the master does not have can look absent or damaged.
			copy = damage(swap, random, 0)
			read("r.-3.7.b_linear", master, copy) { region ->
				val header = copy.size >= SWAP_HEADER && (0..8).all { swap[it] == copy[it] }
				for (i in 0 until 1024) {
					val entry = 21 + i * 17 until 21 + (i + 1) * 17
					val unknown = !header || entry.any { swap[it] != copy[it] }
					region.check(i, either, "swap, round $round", optional = unknown && i !in old)
				}
			} ?: error("a damaged swap must not hide its master, round $round")
		}
		assertTrue(damaged > 50, "$damaged damaged sectors")
	}

	@Test
	fun damagedEnvelope() {
		val chunk = payload(1, 30_000).also { it[0] = 10 }
		val random = Random(11)
		for ((n, encoder) in encoders.withIndex()) {
			if (n == 2) continue // stored as it is, so nothing can show a changed byte
			val file = envelope(n + 1, encoder, chunk)
			var refused = 0
			repeat(300) { round ->
				val copy = damage(file, random, 0)
				if (copy[0] == 10.toByte()) return@repeat // looks like plain NBT
				for (open in listOf({ Envelope.serve(copy) }, { Envelope.unwrap(ByteBuffer.wrap(copy)).let { data -> ByteArray(data.remaining()).also(data::get) } })) try {
					assertArrayEquals(chunk, open(), "compression ${n + 1}, round $round")
				} catch (_: IOException) {
					refused++
				}
			}
			assertTrue(refused > 300, "compression ${n + 1}: $refused refused")
		}
	}

	@Test
	fun notAnEnvelope() {
		val chunk = payload(2).also { it[0] = 10 }
		val bad = arrayListOf(ByteArray(0), byteArrayOf(0, 0, 0, 1), byteArrayOf(0, 0, 0, 1, 3), byteArrayOf(0, 0, 0, 0, 2, 10))
		for (id in listOf(0, 5, 127, 255)) bad += envelope(id, { it }, chunk)
		for ((n, encoder) in encoders.withIndex()) {
			bad += envelope(n + 1, encoder, byteArrayOf(1, 2, 3, 4)) // not a compound
			bad += envelope(n + 1, encoder, ByteArray(0))
			for (lie in listOf(-1, 1, 999_999, -999_999)) bad += envelope(n + 1, encoder, chunk).also { ByteBuffer.wrap(it).run { putInt(0, getInt(0) + lie) } }
		}
		for ((n, bytes) in bad.withIndex()) {
			assertThrows(IOException::class.java, { Envelope.serve(bytes) }, "serve $n")
			assertThrows(IOException::class.java, { Envelope.unwrap(ByteBuffer.wrap(bytes)) }, "unwrap $n")
		}
	}

	private fun envelope(id: Int, encoder: (OutputStream) -> OutputStream, chunk: ByteArray): ByteArray {
		val body = ByteArrayOutputStream().also { out -> encoder(out).use { it.write(chunk) } }.toByteArray()
		return ByteBuffer.allocate(5 + body.size).putInt(body.size + 1).put(id.toByte()).put(body).array()
	}

	// Changes some bits, a range or the length of file, from that position on. Never leaves 0 bytes: that file is set aside.
	private fun damage(file: ByteArray, random: Random, from: Int): ByteArray {
		val at = random.nextInt(maxOf(from, 1), file.size)
		val length = minOf(random.nextInt(1, 65), file.size - at)
		return when (random.nextInt(4)) {
			0 -> file.clone().also { copy -> repeat(random.nextInt(1, 5)) { random.nextInt(from, file.size).let { copy[it] = (copy[it].toInt() xor (1 shl random.nextInt(8))).toByte() } } }
			1 -> file.clone().also { random.nextBytes(it, at, at + length) }
			2 -> file.copyOf(at)
			else -> file.copyOf(at) + file.copyOfRange(at + length, file.size)
		}
	}

	// Null when the region is refused.
	private fun read(name: String, file: ByteArray, swap: ByteArray?, action: (LinearRegion) -> Unit): Unit? {
		val folder = Files.createDirectory(root.resolve("${folders++}"))
		try {
			Files.write(folder.resolve(name), file)
			if (swap != null) Files.write(folder.resolve("$name.swp"), swap)
			val region = try {
				open(folder.resolve(name))
			} catch (_: IOException) {
				return null
			}
			return action(region)
		} finally {
			folder.toFile().deleteRecursively()
		}
	}

	private fun LinearRegion.check(index: Int, allowed: Map<Int, Set<String>>, where: String, optional: Boolean = false) {
		val data = try {
			bytes(index)
		} catch (_: IOException) {
			return assertTrue(optional || index in allowed, "$where: chunk $index never existed")
		}
		if (data == null) assertTrue(optional || index !in allowed, "$where: chunk $index looks absent")
		else assertTrue(sha(data) in allowed[index].orEmpty(), "$where: wrong data in chunk $index")
	}

	private fun sha(data: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))

	private companion object {
		const val SWAP_HEADER = 21 + 1024 * 17
	}
}
