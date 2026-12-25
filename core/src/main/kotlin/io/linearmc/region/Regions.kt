package io.linearmc.region

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.layout.LayoutReader
import io.linearmc.layout.SwapReader
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

/** Opens an `.mca` file with the code of the server. */
fun interface AnvilOpener {
	@Throws(IOException::class)
	fun open(path: Path, folder: Path): RegionStore
}

/** Finds, opens and replaces the region files of a folder. */
object Regions {
	private val LOG = LoggerFactory.getLogger("LinearMC")
	internal val NAME = Regex("""(r\.-?\d+\.-?\d+)\.(mca|linear|b_linear)(\.swp|\.tmp)?""")
	internal val EXTENSIONS = arrayOf(Format.ANVIL.extension, Format.LINEAR.extension, ".b_linear") // in the order find prefers them
	private const val V3 = 4
	private val prepared = HashSet<Path>()
	private val hosted = HashSet<Path>()
	private val retired = ConcurrentHashMap<String, Retired>()
	@Volatile internal var anvil = AnvilOpener { path, _ -> throw IOException("Nothing can open $path: no Anvil opener was set") }
		private set

	@JvmStatic
	fun setAnvil(opener: AnvilOpener) {
		anvil = opener
	}

	/** Saves and opens a small region, which loads every class and native library that a later save needs. */
	@JvmStatic
	@Throws(IOException::class)
	fun warm() {
		val folder = Files.createTempDirectory("linearmc")
		val path = folder.resolve("r.0.0.linear")
		try {
			LinearRegion(path, LinearRegion.LEVEL).use { it.write(0, ByteBuffer.wrap(ByteArray(4096))) }
			LinearRegion(path, LinearRegion.LEVEL).use { it.read(0) }
		} finally {
			FolderFlush.evict(folder)
			Files.deleteIfExists(path)
			Files.delete(folder)
		}
	}

	/**
	 * Repairs what a crash left in [folder]. Call it before the server looks for any region there; only the first call does something.
	 * A swap without its master becomes a `.linear` file, because [find] and the server cannot see a swap.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun prepare(folder: Path): Unit = synchronized(prepared) {
		val key = folder.toAbsolutePath().normalize()
		if (key in prepared) return
		val names = try {
			Files.newDirectoryStream(folder, "r.*").use { files -> files.mapNotNull { NAME.matchEntire("${it.fileName}") } }
		} catch (_: NoSuchFileException) {
			prepared.add(key) // a folder created from now on has nothing to repair
			return
		}
		val (unfinished, files) = names.partition { it.groupValues[3] == ".tmp" }
		for (name in unfinished) if (name.groupValues[2] != "mca") Files.deleteIfExists(folder.resolve(name.value))
		for (region in files.filter { it.groupValues[2] == "b_linear" }.map { it.groupValues[1] }.distinct()) try {
			rescue(folder.resolve("$region.b_linear"), folder.resolve("$region.mca"))
		} catch (e: IOException) {
			LOG.error("Cannot recover {}.b_linear in {}", region, folder, e)
		}
		prepared.add(key)
		Thread.startVirtualThread { count(folder, files.map { it.value }) }
	}

	private fun rescue(old: Path, mca: Path) {
		val target = LinearRegion.linear(old)
		SafeFiles.quarantine(target)
		SafeFiles.quarantine(old)
		if (Files.exists(target)) {
			// The .linear file is the one in use. The old one is deleted only when nothing would be lost.
			val image = SwapReader.read(old) ?: return
			val new = LayoutReader.read(target).apply { unpack() }
			val differ = image.chunks.indices.filter { i -> image.chunks[i]?.let { chunk -> new.chunks[i]?.same(chunk) != true } == true }
			val intact = !image.damaged && image.broken == null
			if (intact && differ.isEmpty()) LinearRegion.discard(old)
			else if (intact && differ.all { new.chunks[it] != null && new.times[it] > image.times[it] }) LOG.info("{} has only older chunks than {} and was moved to {}", old, target.fileName, SafeFiles.setAside(old))
			else LOG.warn("{} differs from {}, which is the file in use. Delete the old file when you do not need it.", old, target.fileName)
		} else if (Files.exists(mca)) {
			LOG.warn("{} is not used, because {} has the same region", old, mca.fileName)
		} else if (!Files.exists(old)) {
			LinearRegion(old, Config.level(old.parent)).rewrite()
		}
	}

	private fun count(folder: Path, names: List<String>) {
		val old = names.count { it.endsWith(".b_linear") || it.endsWith(".linear") && version(folder.resolve(it)) != V3 }
		if (old > 0) LOG.info("{} has {} regions in an old layout. Each one is rewritten as V3 the first time it changes.", folder, old)
	}

	private fun version(path: Path): Int = try {
		Files.newInputStream(path).use { it.readNBytes(9) }.getOrElse(8) { V3.toByte() }.toInt()
	} catch (_: IOException) {
		V3 // gone, or its open will report the problem
	}

	/** The file of an existing region, or null. When there are several, `.mca` wins over `.linear` and `.linear` over `.b_linear`. */
	@JvmStatic
	fun find(folder: Path, x: Int, z: Int): Path? = find(folder, "r.$x.$z")

	private fun find(folder: Path, name: String): Path? {
		for (extension in EXTENSIONS) {
			val path = folder.resolve(name + extension)
			if (Files.isRegularFile(path)) return path
		}
		return null
	}

	/** The file of an existing region, or the one that [format] would create. */
	@JvmStatic
	fun resolve(folder: Path, x: Int, z: Int, format: Format): Path = find(folder, x, z) ?: folder.resolve("r.$x.$z${format.extension}")

	/**
	 * Opens a region in any format, or an empty one at [path]. Waits when the same region is still being closed.
	 * If that region cannot be saved, it is the one returned: its file is older than what it has in memory.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun open(path: Path, level: Int): RegionStore {
		retired[key(path)]?.reopen()?.let { return it }
		val anvilPath = "$path".endsWith(Format.ANVIL.extension)
		if (!anvilPath) SafeFiles.quarantine(path) // another file may have the region
		val file = existing(path)
		if ("$file".endsWith(Format.ANVIL.extension)) return anvil.open(file, file.toAbsolutePath().parent)
		val region = LinearRegion(file, level)
		return if (existing(path) == file) region else open(path, level) // a conversion moved the region meanwhile
	}

	// Path, or the file its region has now when path does not exist.
	private fun existing(path: Path): Path =
		if (Files.exists(path)) path else find(path.toAbsolutePath().parent, "${path.fileName}".substringBeforeLast('.')) ?: path

	/**
	 * Call it before the server opens [path] itself, and open what it returns: the region may have a new file by now.
	 * An `.mca` file that went through here is never deleted by [swap], because the server may write to its open handle.
	 */
	@JvmStatic
	fun hosted(path: Path): Path = synchronized(hosted) {
		val file = existing(path)
		if ("$file".endsWith(Format.ANVIL.extension)) hosted.add(file.toAbsolutePath().normalize())
		file
	}

	/**
	 * Registers a region that leaves the cache. Call it while the cache is locked, and [drain] after unlocking.
	 * Pass the [RegionStore] itself: if it cannot be saved, it stays here for the next [open] of the region.
	 */
	@JvmStatic
	fun retire(path: Path, region: AutoCloseable) {
		val key = key(path)
		val entry = Retired(key, region)
		retired.put(key, entry)?.let(::finish)
	}

	/** Closes every retired region. */
	@JvmStatic
	fun drain() = retired.values.forEach(::finish)

	/** Waits until the region at [path] is closed, if it left the cache. Throws when its file is older than what is in memory: then only [open] may open it. */
	@JvmStatic
	@Throws(IOException::class)
	fun settle(path: Path) {
		if (!retired.isEmpty()) retired[key(path)]?.settle()
	}

	private fun finish(entry: Retired) = try {
		entry.close()
	} catch (e: Exception) {
		LOG.error("Cannot save {}, which left the cache. It is kept in memory to try again.", entry.key, e)
	}

	private class Retired(val key: String, private val region: AutoCloseable) {
		private var closed = false
		private var reopened = false // in use again, because it could not be saved

		// Leaves the map only after the region is closed, so an open that finds it waits here.
		@Synchronized
		fun close() {
			if (reopened && !isUnsaved()) leave()
			if (closed || reopened) return
			try {
				region.close()
			} catch (e: Exception) {
				if (region is RegionStore && region.isDirty()) throw e
				LOG.error("Cannot close {}", key, e)
			}
			closed = true
			leave()
		}

		@Synchronized
		fun settle() {
			close()
			if (reopened && isUnsaved()) throw IOException("$key could not be saved and is open again")
		}

		// Closes the region, or gives it back when it cannot be saved. Then it stays in the map until its changes are on disk.
		@Synchronized
		fun reopen(): RegionStore? {
			try {
				close()
			} catch (e: Exception) {
				LOG.error("Cannot save {}. It stays open.", key, e)
				reopened = true
				return region as RegionStore
			}
			return if (reopened && isUnsaved()) region as RegionStore else null
		}

		// Waits for a flush in the background, which may still fail.
		private fun isUnsaved(): Boolean = (region as RegionStore).run { settle(); isDirty() }

		private fun leave() {
			retired.remove(key, this)
		}
	}

	// The same for every file of a region, whatever its extension.
	private fun key(path: Path) = path.toAbsolutePath().normalize().toString().substringBeforeLast('.')

	/**
	 * Puts [staged], which already has its final name in another folder, in place of [source] and returns its new path.
	 * A source with another extension is deleted after the new file is safe.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun swap(staged: Path, source: Path): Path = swap(staged, source) {}

	// Runs check right before the source is replaced or hidden, and again before it is deleted. When the second one throws, the new file goes away again.
	internal fun swap(staged: Path, source: Path, check: () -> Unit): Path = synchronized(hosted) {
		val target = source.resolveSibling("${staged.fileName}")
		if (target != source && isHosted(source)) throw IOException("$source is in use by the server")
		SafeFiles.force(staged)
		check()
		val stamp = SafeFiles.stamp(staged)
		SafeFiles.move(staged, target)
		if (target == source) return target
		try {
			check()
		} catch (e: IOException) {
			if (SafeFiles.stamp(target) == stamp) Files.delete(target)
			throw e
		}
		LinearRegion.discard(source)
		target
	}

	/** Call it when the server will not write to the `.mca` file at [path] any more, so that [swap] may replace it. */
	@JvmStatic
	fun release(path: Path): Unit = synchronized(hosted) { hosted.remove(path.toAbsolutePath().normalize()) }

	// Runs action while no conversion replaces or deletes a file. Every folder has the same lock, so action must be short.
	internal fun <T> locked(action: () -> T): T = synchronized(hosted, action)

	// Deletes a region file that another one makes redundant.
	internal fun discard(path: Path, check: () -> Unit) = synchronized(hosted) {
		check()
		LinearRegion.discard(path)
	}

	// Whether the server may have a handle to this .mca, so that it must stay.
	internal fun isHosted(path: Path): Boolean = synchronized(hosted) { path.toAbsolutePath().normalize() in hosted }

	/** Whether [path] is a link to nothing, which a Linear region must not replace with a new file. */
	@JvmStatic
	fun isBrokenLink(path: Path, format: Format): Boolean = format == Format.LINEAR && Files.isSymbolicLink(path) && !Files.exists(path)
}
