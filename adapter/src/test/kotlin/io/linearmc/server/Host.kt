package io.linearmc.server

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult
import io.papermc.paper.configuration.GlobalConfiguration
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.nbt.NbtUtils
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionFileStorage
import net.minecraft.world.level.chunk.storage.RegionStorageInfo

// Helpers that the tests share. They use the storage of the server the way its chunk system does.
internal object Host {
	private val constructor by lazy {
		SharedConstants.tryDetectVersion()
		Bootstrap.bootStrap()
		RegionFileStorage::class.java.getDeclaredConstructor(RegionStorageInfo::class.java, Path::class.java, Boolean::class.java).apply { isAccessible = true }
	}

	fun storage(folder: Path, type: String = "chunk"): RegionFileStorage = constructor.newInstance(RegionStorageInfo("world", Level.OVERWORLD, type), folder, false)

	// How many regions a storage keeps open.
	fun cache(size: Int) {
		storage(Path.of("unused"))
		val type = GlobalConfiguration::class.java
		val config = GlobalConfiguration.get() ?: type.getDeclaredConstructor().apply { isAccessible = true }.newInstance().also { new ->
			type.getDeclaredMethod("set", type).apply { isAccessible = true }.invoke(null, new)
		}
		val misc = type.getField("misc")
		if (misc.get(config) == null) misc.set(config, misc.type.declaredConstructors.single().apply { isAccessible = true }.newInstance(config))
		config.misc.regionFileCacheSize = size
	}

	// Runs before each step of writing a region file, on the thread that writes it.
	fun beforeSave(action: (String) -> Unit) {
		val files = Class.forName("io.linearmc.region.SafeFiles")
		files.getMethod("setStep", Function1::class.java).invoke(files.getField("INSTANCE").get(null), action)
	}

	// A region in the oldest layout with a swap. The forks have it on the class path, and the adapter in the folder of the core.
	fun golden(target: Path) {
		val file = "golden/blinear-master/r.-3.7.b_linear"
		(javaClass.classLoader.getResourceAsStream(file) ?: Files.newInputStream(Path.of("../core/src/test/resources", file))).use { Files.copy(it, target) }
	}

	fun <T> start(action: Callable<T>) = FutureTask(action).also { Thread(it).apply { isDaemon = true }.start() }
}

internal fun chunk(x: Int, z: Int, marker: Int) = CompoundTag().apply {
	putInt("xPos", x)
	putInt("zPos", z)
	putInt("marker", marker)
	NbtUtils.addCurrentDataVersion(this)
}

// Without a marker it deletes the chunk.
internal fun RegionFileStorage.save(x: Int, z: Int, marker: Int?) = `moonrise$finishWrite`(x, z, `moonrise$startWrite`(x, z, allowNull(marker?.let { chunk(x, z, it) })))

// The server takes null here, but its annotations deny it.
@Suppress("UNCHECKED_CAST")
internal fun <T> allowNull(value: T?) = value as T

internal fun RegionFileStorage.load(x: Int, z: Int): Int? {
	while (true) {
		val data = `moonrise$readData`(x, z)
		val tag = when (data.result()) {
			ReadResult.NO_DATA -> return null
			ReadResult.HAS_DATA -> `moonrise$finishRead`(x, z, data) ?: continue
			ReadResult.SYNC_READ -> data.syncRead()
		}
		return tag.getInt("marker").get()
	}
}

// The handle that a thread has after the storage unlocked its cache.
internal fun RegionFileStorage.handle(x: Int, z: Int): RegionFile = `moonrise$getRegionFileIfExists`(x, z)!!

internal fun RegionFile.marker(x: Int, z: Int): Int? = getChunkDataInputStream(ChunkPos(x, z))?.use { NbtIo.read(it).getInt("marker").get() }
