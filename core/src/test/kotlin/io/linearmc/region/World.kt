package io.linearmc.region

import com.sun.management.ThreadMXBean
import io.linearmc.flush.FolderFlush
import io.linearmc.layout.BucketLayout
import io.linearmc.layout.Golden
import io.linearmc.layout.Layout
import io.linearmc.layout.RegionImage
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals

// Helpers that the region tests share.
internal fun key(index: Int) = ChunkKey.of(index and 31, index shr 5)

internal fun payload(seed: Int, size: Int = 200) = Random(seed).nextBytes(size).also { it.fill(7, 0, size / 2) }

internal fun LinearRegion.write(index: Int, data: ByteArray) = write(key(index), ByteBuffer.wrap(data))

internal fun RegionStore.bytes(index: Int): ByteArray? = read(key(index))?.use { it.readAllBytes() }

internal fun open(path: Path) = LinearRegion(path, 6)

// Copies a golden folder, a region with all its files, and returns its main path.
internal fun copy(fixture: Golden.Fixture, folder: Path): Path {
	val source = Golden.root.resolve(fixture.path)
	val name = source.fileName.toString().removeSuffix(".swp")
	for (file in listOf(name, "$name.swp")) source.resolveSibling(file).let { if (Files.exists(it)) Files.copy(it, folder.resolve(file)) }
	return folder.resolve(name)
}

internal fun fixture(path: String) = Golden.fixtures.single { it.path == path }

// Requires exactly the chunks of the fixture, except where change has another content (null = deleted).
internal fun check(region: LinearRegion, fixture: Golden.Fixture, change: Map<Int, ByteArray?> = emptyMap()) {
	val image = RegionImage(Layout.V3, 0)
	for (index in 0 until 1024) {
		if (index in change) assertArrayEquals(change[index], region.bytes(index), "${fixture.path}: chunk $index")
		image.chunks[index] = if (index in change) null else region.chunk(index)
		image.times[index] = if (index in change || image.chunks[index] == null) 0 else region.seconds(key(index))
	}
	Golden.compare(fixture.path, image, fixture.chunks - change.keys)
}

internal fun files(folder: Path): Map<String, ByteArray> = Files.walk(folder).use { walk ->
	walk.filter(Files::isRegularFile).toList().associate { folder.relativize(it).toString() to Files.readAllBytes(it) }
}

internal fun same(before: Map<String, ByteArray>, after: Map<String, ByteArray>) {
	assertEquals(before.keys, after.keys)
	for ((name, bytes) in before) assertArrayEquals(bytes, after[name], name)
}

internal fun save(path: Path, image: RegionImage) = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
	BucketLayout.write(it, image.grid, image.frames, image.hashes)
}

// Undoes what a test changed for the whole process, also when it failed. A folder with a region that can never be saved would stay registered,
// and every later flush of all folders would count its failure.
internal fun resetGlobals() {
	SafeFiles.step = {}
	LinearRegion.marker = LinearRegion.TRACK
	FolderFlush.setListener { _, _, _ -> }
	for (name in listOf("folders", "aliases")) (FolderFlush::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null) as MutableMap<*, *>).clear()
}

// Far below any size that a damaged file claims in the tests.
internal const val SMALL = 16L shl 20

// Bytes that action allocates on this thread.
internal fun allocated(action: () -> Unit): Long {
	val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
	val before = threads.currentThreadAllocatedBytes
	action()
	return threads.currentThreadAllocatedBytes - before
}
