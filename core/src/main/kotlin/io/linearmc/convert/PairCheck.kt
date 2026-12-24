package io.linearmc.convert

import io.linearmc.config.Format
import io.linearmc.layout.Layout
import io.linearmc.layout.LayoutReader
import io.linearmc.layout.SwapReader
import io.linearmc.region.Aside
import io.linearmc.region.ChunkBuffer
import io.linearmc.region.ChunkKey
import io.linearmc.region.Envelope
import io.linearmc.region.Packed
import io.linearmc.region.Regions
import io.linearmc.region.SafeFiles
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import org.slf4j.LoggerFactory

internal const val ANVIL_HEADER = 8192 // 1024 positions of chunks, then 1024 times
internal const val ANVIL_TIMES = 4096

internal fun isAnvil(path: Path) = "$path".endsWith(Format.ANVIL.extension)

// Every chunk of a region file and its time. Reading one does not change the file.
internal class Content(
	@JvmField val chunks: Array<Packed?>,
	@JvmField val times: IntArray,
	// The file as it was read, to notice a later change.
	val stamp: String,
	// Why the file is copied aside before it is replaced or deleted, or null when the chunks are all there is in it.
	val aside: Aside? = null,
) {
	val count get() = chunks.count { it != null }

	// Whether other has all of these chunks with the same bytes.
	fun isIn(other: Content): Boolean = chunks.indices.all { i ->
		val chunk = chunks[i] ?: return@all true
		other.chunks[i]?.let { chunk.same(it) || Envelope.plain(chunk).contentEquals(Envelope.plain(it)) } == true
	}

	// Whether other had every one of these chunks at the same time.
	fun hasTimes(other: Content): Boolean = chunks.indices.all { chunks[it] == null || times[it] == other.times[it] }

	companion object {
		private val LOG = LoggerFactory.getLogger("LinearMC")

		// Throws when any part of the file cannot be read.
		fun read(path: Path): Content {
			if (isAnvil(path)) return readAnvil(path)
			val stamp = SafeFiles.stamp(path)
			val image = if ("$path".endsWith(".linear")) LayoutReader.read(path) else SwapReader.read(path) ?: throw IOException("$path has no valid chunk")
			image.broken?.let { throw it }
			if (image.damaged) throw IOException("The .swp of $path has damaged chunks")
			image.unpack()
			return Content(image.chunks, image.times, stamp, if (image.layout == Layout.PUMPKIN) Aside.PUMPKIN else null)
		}

		private fun readAnvil(path: Path): Content {
			val chunks = arrayOfNulls<Packed>(1024)
			val times = IntArray(1024)
			val header = Files.newInputStream(path).use { it.readNBytes(ANVIL_HEADER) }
			if (header.isEmpty()) return Content(chunks, times, SafeFiles.stamp(path))
			if (header.size < ANVIL_HEADER) throw IOException("Source too small to hold a valid .mca header (${header.size} bytes): $path")
			val table = ByteBuffer.wrap(header).asIntBuffer()
			var unread = 0
			Regions.anvil.open(path, path.toAbsolutePath().parent).use { store ->
				for (i in chunks.indices) {
					if (table.get(i) == 0) continue
					val data = store.read(ChunkKey.of(path, i))?.use { it.readAllBytes() }
					if (data == null || data.isEmpty()) {
						unread++
						continue
					}
					chunks[i] = ChunkBuffer.pack(ByteBuffer.wrap(data))
					times[i] = table.get(1024 + i)
				}
			}
			if (unread > 0) LOG.warn("The server cannot read {} chunks of {}. The file is copied to {} before it is deleted.", unread, path, Aside.CONFLICT.folder)
			// Taken last, because the server code pads a file that it closes. A write while it was read is caught by Regions.hosted.
			return Content(chunks, times, SafeFiles.stamp(path), if (unread > 0) Aside.CONFLICT else null)
		}
	}
}

// The files of a region differ, or one cannot be read, in a way that only the operator can solve. Trying again does not help.
internal class Conflict(reason: String) : IOException(reason)

// Which file of a region has every chunk. The other readable ones are redundant, and the unreadable ones can move aside.
internal class Verdict(val keep: Path, val contents: Map<Path, Content>, val unreadable: Set<Path>) {
	val content = contents.getValue(keep)
}

// The one rule for a region with several files: nothing readable goes away unless another file has the same chunks.
internal object PairCheck {
	// Files come in the order in which the server looks for them, so it uses the first.
	fun judge(files: List<Path>, target: Path): Verdict {
		val contents = LinkedHashMap<Path, Content>()
		val errors = LinkedHashMap<Path, Exception>()
		for (file in files) try {
			contents[file] = Content.read(file)
		} catch (e: Exception) {
			errors[file] = e
		}
		if (files.size == errors.size) throw errors.values.singleOrNull() ?: Conflict("shadow pair: no file can be read (${errors.values.joinToString { "${it.message}" }}); all left untouched for inspection")
		// The target comes first: when it has everything, an earlier conversion only missed its last step.
		val keep = (listOf(target) + files).find { file -> contents[file]?.let { all -> contents.values.all { it.isIn(all) } } == true }
			?: throw Conflict("shadow pair: ${contents.keys.joinToString(" and ") { "${it.fileName}" }} hold chunks that are missing from each other or differ; both files left untouched for operator comparison")
		for ((file, error) in errors) {
			// The target would be replaced, and a file after keep is one that nobody uses. Any other may be the best copy after a repair.
			if (file != target && (keep == target || files.indexOf(file) < files.indexOf(keep))) {
				throw Conflict("shadow pair: source unreadable (${error.message}); shadow left untouched for inspection")
			}
		}
		return Verdict(keep, contents, errors.keys)
	}

	// Sets aside what has nothing to convert: a file of 0 bytes, a swap with a cut header, and a swap that has no valid chunk and no master.
	// Returns false when nothing of path is left.
	fun isUsable(path: Path): Boolean {
		if (isAnvil(path)) return true
		val swap = path.resolveSibling("${path.fileName}.swp")
		if (!Files.exists(swap)) SafeFiles.quarantine(path)
		else if (if (Files.exists(path)) !SwapReader.hasHeader(path) else SwapReader.read(path) == null) LOG.warn("{} cannot be read and was moved to {}", swap, SafeFiles.setAside(swap))
		else return true
		return Files.exists(path)
	}

	private val LOG = LoggerFactory.getLogger("LinearMC")
}
