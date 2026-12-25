package io.linearmc.server

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData
import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.region.LinearRegion
import io.linearmc.region.RegionStore
import io.linearmc.region.Regions
import java.io.File
import java.io.IOException
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.regex.Pattern
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionStorageInfo
import org.slf4j.LoggerFactory

/**
 * What the storage of the server calls to find, open and evict region files.
 *
 * The server uses a file after it unlocked its cache, so another thread can evict the region in between. That is harmless, because a region
 * has one [LinearRegion] while anything can still use it: evicting saves the region without closing it, and opening it again finds the same one.
 * After a conversion to `.mca` the server has a file of its own, and an old [LinearFile] works on that one, see [Entry.use].
 */
object HostFiles {
	private val LOG = LoggerFactory.getLogger("LinearMC")
	private val regions = ConcurrentHashMap<Path, Entry>() // by path without extension, which a conversion can change
	private val collected = ReferenceQueue<LinearRegion>()
	private val evicted = ConcurrentLinkedQueue<LinearRegion>()
	private const val STAGING = "new_" // what the upgrader puts before the name of a folder

	/** The name of a region file in any format, with its coordinates in groups 1 and 2. */
	@JvmField
	val NAME: Pattern = Pattern.compile("""r\.(-?\d+)\.(-?\d+)\.(mca|linear|b_linear)""")

	// A thread with a LinearFile or a FolderFlush with unsaved changes keeps the region. After both are gone the file has everything.
	internal class Entry(val key: Path, region: LinearRegion) : WeakReference<LinearRegion>(region, collected) {
		private var path: Path? = null // the .mca file, once the server uses it in place of the region
		private var file: RegionFile? = null // the one that the server has open for it
		private var closed = false
		@Volatile var isConverted = false
			private set

		// From now on only the server may write to the file.
		@Synchronized
		fun convert(path: Path, open: () -> RegionFile): RegionFile {
			get()?.close()
			this.path = path
			isConverted = true
			return open().also { file = it }
		}

		@Synchronized
		fun retire(old: RegionFile) {
			old.close()
			if (file === old) file = null
		}

		// Waits for a conversion that has just closed the region.
		@Synchronized
		fun wasConverted() = isConverted

		// The server closed its storage, and another one may open the file without this entry.
		@Synchronized
		fun close() {
			closed = true
			file = null
		}

		// Runs action on the .mca file. The lock keeps the server from closing or opening it meanwhile, because two writers would break it.
		@Synchronized
		fun <T> use(action: (RegionStore) -> T): T {
			if (closed) throw IOException("The storage of $path is closed")
			file?.let { return action(AnvilStore(it)) }
			return AnvilStore.open(path!!, path!!.parent).use(action)
		}
	}

	init {
		Regions.setAnvil(AnvilStore)
	}

	/** The file name of the region of a chunk, in the format it has or the one that a new region gets. Use it in place of the `.mca` name. */
	@JvmStatic
	@Throws(IOException::class)
	fun name(folder: Path, chunkX: Int, chunkZ: Int): String {
		Regions.prepare(folder)
		val format = format(folder, chunkX shr 5, chunkZ shr 5)
		val path = Regions.hosted(Regions.resolve(folder, chunkX shr 5, chunkZ shr 5, format))
		if (Regions.isBrokenLink(path, format) && Config.haltsOnBrokenLink(folder)) {
			LOG.error("Linear region file {} is a broken symbolic link, crashing to prevent data loss", path)
			MinecraftServer.getServer()?.halt(false)
			throw IOException("LinearMC: refusing broken region symlink: $path")
		}
		return "${path.fileName}"
	}

	// The upgrader recreates the regions of a folder in one beside it, which no world has in its configuration. There each region keeps its format.
	private fun format(folder: Path, x: Int, z: Int): Format {
		val origin = origin(folder)
		if (origin == folder) return Config.format(folder)
		val source = Regions.find(origin, x, z) ?: return Config.format(origin)
		return if (isAnvil(source)) Format.ANVIL else Format.LINEAR
	}

	private fun origin(folder: Path): Path = folder.resolveSibling("${folder.fileName}".removePrefix(STAGING))

	/** Whether a region has a file, where [path] is from [name]. Use it in place of [Files.exists], because a conversion may have moved the file just now. */
	@JvmStatic
	fun exists(path: Path): Boolean = Files.exists(Regions.hosted(path))

	/** Use it in place of the constructor of [RegionFile]. A new region gets its file here, so the server never takes it for a missing one. */
	@JvmStatic
	@Throws(IOException::class)
	fun open(info: RegionStorageInfo, path: Path, folder: Path, sync: Boolean): RegionFile {
		forget()
		while (true) {
			val file = Regions.hosted(path)
			if (isAnvil(file)) {
				val entry = regions[key(file)] ?: return RegionFile(info, file, folder, sync)
				return entry.convert(file) { RegionFile(info, file, folder, sync) }
			}
			return find(file, folder) ?: continue
		}
	}

	// Null when a conversion moved the region to an .mca file just now.
	private fun find(file: Path, folder: Path): LinearFile? {
		var found: LinearFile? = null
		regions.compute(key(file)) { key, entry ->
			entry?.get()?.let {
				found = LinearFile(it, entry)
				return@compute entry
			}
			val store = Regions.open(file, Config.level(origin(folder)))
			if (store is LinearRegion) Entry(key, store.also { it.create() }).also { found = LinearFile(store, it) } else null.also { store.close() }
		}
		return found
	}

	/** Prepares the write of a chunk to [file]. Use it in place of the method of the same name in [RegionFile]. */
	@JvmStatic
	@Throws(IOException::class)
	fun startWrite(file: RegionFile, tag: CompoundTag, pos: ChunkPos): WriteData =
		if (file is LinearFile) file.startWrite(tag, pos) else file.`moonrise$startWrite`(tag, pos)

	/** Counts a search in the cache of [folder], where [cached] is the result. */
	@JvmStatic
	fun count(folder: Path, cached: Any?) {
		val stats = FolderFlush.of(folder).stats
		if (cached == null) stats.miss() else if (cached !is Optional<*> || cached.isPresent) stats.hit()
	}

	/** Use it in place of closing a file that leaves the cache. It only takes note of a Linear region, and [drain] saves it. */
	@JvmStatic
	@Throws(IOException::class)
	fun retire(file: RegionFile) {
		if (file is LinearFile) evicted.add(file.region) else regions[key(file.path)]?.retire(file) ?: file.close()
	}

	/**
	 * Saves the regions that left the cache. Call it at the end of each operation of the storage, after unlocking the cache.
	 * Never call it between finding an `.mca` file and using it: other threads would have the time of a whole save to evict and close that file.
	 */
	@JvmStatic
	fun drain() {
		while (true) {
			val region = evicted.poll() ?: return
			try {
				region.rest()
			} catch (e: IOException) {
				LOG.error("Cannot save {}, which left the cache. It stays in memory to try again.", region.path, e)
			}
		}
	}

	/** Call it after the server closed the storage of [folder]. A region that cannot be saved stays in memory, and saving it is tried again. */
	@JvmStatic
	fun close(folder: Path) {
		val parent = folder.toAbsolutePath().normalize()
		for (entry in regions.values) if (entry.key.parent == parent) try {
			entry.get()?.let(::close)
			entry.close()
		} catch (e: IOException) {
			LOG.error("Cannot save {}. It stays in memory to try again.", entry.key, e)
		}
		FolderFlush.evict(folder)
	}

	// Saves the region and refuses later writes. One that cannot be saved stays the region of its file.
	internal fun close(region: LinearRegion) {
		regions.compute(key(region.path)) { _, entry ->
			region.close()
			entry?.takeIf { it.get() !== region }
		}
	}

	/**
	 * Puts the region that the upgrader wrote in place of [source]. The file of the new region can have another extension than [staged].
	 * Returns false when there is none. Throws and leaves [source] as it is when the new region has changes that cannot be saved.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun swap(staged: Path, source: Path): Boolean {
		val file = Regions.hosted(staged)
		if (!Files.exists(file)) return false
		for (path in listOf(file, source)) regions[key(path)]?.get()?.let(::close)
		Regions.release(source)
		if (isAnvil(file)) moveExternals(file, source.parent)
		Regions.swap(file, source)
		return true
	}

	/** Lists the file of each region in [folder], for the upgrader. */
	@JvmStatic
	fun list(folder: File): Array<File>? {
		if (!folder.isDirectory) return null
		Regions.prepare(folder.toPath())
		val regions = (folder.list() ?: return null).map(NAME::matcher).filter { it.matches() }.map { it.group(1).toInt() to it.group(2).toInt() }
		return regions.distinct().mapNotNull { (x, z) -> Regions.find(folder.toPath(), x, z)?.toFile() }.toTypedArray()
	}

	// The chunks that are too big for an .mca file. The upgrader deletes its folder at the end, with those that are still there.
	private fun moveExternals(region: Path, to: Path) {
		val (x, z) = NAME.matcher("${region.fileName}").also { it.matches() }.run { group(1).toInt() to group(2).toInt() }
		for (chunkX in x * 32..x * 32 + 31) for (chunkZ in z * 32..z * 32 + 31) {
			val file = region.resolveSibling("c.$chunkX.$chunkZ.mcc")
			if (Files.exists(file)) Files.move(file, to.resolve(file.fileName), StandardCopyOption.ATOMIC_MOVE)
		}
	}

	private fun forget() {
		while (true) {
			val entry = collected.poll() as Entry? ?: return
			regions.remove(entry.key, entry)
		}
	}

	private fun isAnvil(path: Path) = "$path".endsWith(Format.ANVIL.extension)

	private fun key(path: Path) = path.toAbsolutePath().normalize().let { it.resolveSibling("${it.fileName}".substringBeforeLast('.')) }
}
