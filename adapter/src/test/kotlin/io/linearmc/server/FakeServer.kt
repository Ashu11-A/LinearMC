package io.linearmc.server

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor
import ca.spottedleaf.concurrentutil.executor.queue.PrioritisedTaskQueue
import ca.spottedleaf.moonrise.common.util.TickThread
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler
import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.save.CoupledSave
import io.papermc.paper.configuration.WorldConfiguration
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.function.Supplier
import net.minecraft.commands.CommandSourceStack
import net.minecraft.core.RegistryAccess
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.dedicated.DedicatedPlayerList
import net.minecraft.server.dedicated.DedicatedServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.players.NameAndId
import net.minecraft.util.ProblemReporter
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.level.storage.LevelStorageSource
import net.minecraft.world.level.storage.ValueOutput
import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.craftbukkit.CraftWorld
import org.junit.jupiter.api.Assertions.assertTrue
import sun.misc.Unsafe

private val UNSAFE = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

// The real constructors need a whole server, so no constructor runs here. Fields that a test does not set are null.
@Suppress("UNCHECKED_CAST")
private fun <T> bare(type: Class<T>) = UNSAFE.allocateInstance(type) as T

// Does not check the type of the field, so a fake can stand in for a final class if the server only calls it through a parent type.
private fun set(target: Any, type: Class<*>, field: String, value: Any) = UNSAFE.putObject(target, UNSAFE.objectFieldOffset(type.getDeclaredField(field)), value)

@Suppress("UNCHECKED_CAST")
private fun <T> none() = null as T

// A server with one world and one player. Its chunk writes go through the I/O code and the region storage of the server.
internal class FakeServer : DedicatedServer(none(), none(), none(), none(), none(), none(), none(), none(), none(), none()) {
	lateinit var level: FakeLevel
	lateinit var players: FakePlayers
	private lateinit var access: LevelStorageSource.LevelStorageAccess

	val marker: Path get() = getWorldPath(LevelResource.ROOT).resolve("linear-checkpoint/save-all.done")

	override fun getAllLevels(): Iterable<ServerLevel> = listOf(level)
	override fun getPlayerList(): DedicatedPlayerList = players
	override fun saveAllChunks(silent: Boolean, flush: Boolean, force: Boolean): Boolean {
		FakeLevel.saveChunks(level.manager, flush)
		return true
	}

	// Waits for everything that may still write here, and leaves nothing of this server to the next test.
	fun end() {
		level.broken = false
		level.open = true
		MoonriseRegionFileIO.flush(level)
		FolderFlush.evictAll()
		CoupledSave.finishStop(500)
		FolderFlush.shutdown()
		access.close()
		fresh(null)
	}

	fun source(messages: MutableList<String>): CommandSourceStack = bare(FakeSource::class.java).also {
		it.fakeServer = this
		it.messages = messages
	}

	companion object {
		fun start(folder: Path, format: Format, coupled: Boolean): FakeServer {
			Host.beforeSave {}
			Host.cache(256)
			val server = bare(FakeServer::class.java)
			server.access = LevelStorageSource.createDefault(folder).createAccess("world")
			server.storageSource = server.access
			server.level = FakeLevel.create(server, folder.resolve("world/region"), format)
			server.players = bare(FakePlayers::class.java)
			server.players.player = bare(FakePlayer::class.java).also { it.fakeLevel = server.level }
			server.players.folder = Files.createDirectories(server.access.getLevelPath(LevelResource.PLAYER_DATA_DIR))
			fresh(server)
			CoupledSave.configure(coupled, 3600)
			return server
		}

		private fun fresh(server: FakeServer?) {
			RegionHost.current = null
			call(CoupledSave, "reset")
			call(FolderFlush.Companion, "setPool", Class.forName("io.linearmc.flush.FlushPool").getConstructor().newInstance())
			HostSave::class.java.getDeclaredField("last").apply { isAccessible = true }.set(null, null)
			MinecraftServer::class.java.getDeclaredField("SERVER").apply { isAccessible = true }.set(null, server)
			// The player storage asks it for the online mode, which is off.
			val bukkit = Proxy.newProxyInstance(FakeServer::class.java.classLoader, arrayOf(Server::class.java)) { _, method, _ -> if (method.returnType == Boolean::class.java) false else null }
			Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }.set(null, bukkit.takeIf { server != null })
		}

		// The core keeps these to its own tests, and their compiled names end with the name of its module.
		private fun call(target: Any, name: String, vararg values: Any) {
			target.javaClass.methods.first { it.name.startsWith("$name$") }.invoke(target, *values)
		}
	}
}

internal class FakeLevel : ServerLevel(none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none()) {
	lateinit var fakeServer: FakeServer
	lateinit var manager: ChunkHolderManager
	lateinit var storage: net.minecraft.world.level.chunk.storage.RegionFileStorage
	private lateinit var settings: WorldConfiguration
	private lateinit var craft: FakeWorld
	@Volatile var open = false // whether chunk writes can run
	@Volatile var broken = false // whether they fail
	@Volatile var stuck = false // whether the server gives up waiting for them
	@Volatile var marker = 0 // in the only chunk, 0 while it has no change to save

	override fun getServer(): MinecraftServer = fakeServer
	override fun getWorld(): CraftWorld = craft
	override fun dimension(): ResourceKey<Level> = Level.OVERWORLD // the server logs it when a write fails
	override fun paperConfig(): WorldConfiguration = settings

	// Closes the chunk system like the stop of the server.
	fun shutdown() {
		MoonriseRegionFileIO.flush(this)
		storage.close()
		`moonrise$getChunkTaskScheduler`().setShutdown(true)
	}

	private inner class Controller(queue: PrioritisedExecutor) : RegionDataController(RegionFileType.CHUNK_DATA, queue, queue) {
		override fun getCache() = storage
		override fun startWrite(x: Int, z: Int, tag: CompoundTag): WriteData = storage.`moonrise$startWrite`(x, z, tag)
		override fun finishWrite(x: Int, z: Int, data: WriteData) = if (broken) throw IOException("no space") else storage.`moonrise$finishWrite`(x, z, data)
		override fun readData(x: Int, z: Int): ReadData = storage.`moonrise$readData`(x, z)
		override fun finishRead(x: Int, z: Int, data: ReadData): CompoundTag? = storage.`moonrise$finishRead`(x, z, data)
	}

	companion object {
		private val levels = ConcurrentHashMap<Any, FakeLevel>()

		fun create(server: FakeServer, folder: Path, format: Format): FakeLevel {
			Config.force(folder, format)
			val level = bare(FakeLevel::class.java)
			level.fakeServer = server
			level.storage = Host.storage(folder)
			level.craft = bare(FakeWorld::class.java)
			level.settings = bare(WorldConfiguration::class.java).also { it.chunks = bare(WorldConfiguration.Chunks::class.java) }
			level.manager = bare(ChunkHolderManager::class.java)
			levels[level.manager] = level
			val scheduler = bare(ChunkTaskScheduler::class.java)
			set(scheduler, ChunkTaskScheduler::class.java, "chunkHolderManager", level.manager)
			set(level, ServerLevel::class.java, "chunkTaskScheduler", scheduler)
			val queue = PrioritisedTaskQueue()
			for (field in listOf("chunkDataController", "poiDataController", "entityDataController")) set(level, ServerLevel::class.java, field, level.Controller(queue))
			Thread {
				while (true) if (!level.open || !queue.executeTask()) Thread.sleep(1)
			}.apply { isDaemon = true }.start()
			return level
		}

		@JvmStatic
		fun saveChunks(manager: Any, flush: Boolean) {
			val level = levels[manager]!!
			if (level.marker != 0) MoonriseRegionFileIO.scheduleSave(level, 0, 0, chunk(0, 0, level.marker), RegionFileType.CHUNK_DATA)
			level.marker = 0
			if (flush && !level.stuck) MoonriseRegionFileIO.flush(level)
		}
	}
}

internal class FakeWorld : CraftWorld(none(), none(), none(), none()) {
	override fun getName() = "world"
}

// Saves its player the way the player storage does with our hooks.
internal class FakePlayers : DedicatedPlayerList(none(), none(), none()) {
	lateinit var player: FakePlayer
	lateinit var folder: Path
	@Volatile var interval = 0 // of the last periodic save

	val file: Path get() = folder.resolve("${FakePlayer.ID}.dat")

	override fun getPlayers(): List<ServerPlayer> = listOf(player)
	override fun saveAll() = save()
	override fun saveAll(interval: Int) {
		this.interval = interval
		save()
	}

	fun save() {
		if (PlayerHooks.save(folder, player)) return
		val tmp = Files.createTempFile(folder, "${FakePlayer.ID}-", ".dat")
		NbtIo.writeCompressed(chunk(0, 0, player.marker), tmp)
		PlayerHooks.replace(file, tmp, folder.resolve("${FakePlayer.ID}.dat_old"))
	}

	// The marker in the file, and in the save that is not written yet.
	fun written(): Int? = if (Files.exists(file)) NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()).getInt("marker").get() else null
	fun staged(): Int? = PlayerHooks.load(folder, NameAndId(FakePlayer.ID, "Player"), ".dat")?.getInt("marker")?.get()
}

internal class FakePlayer : ServerPlayer(none(), none(), none(), none()) {
	lateinit var fakeLevel: FakeLevel
	@Volatile var marker = 0

	override fun level(): ServerLevel = fakeLevel
	override fun registryAccess(): RegistryAccess = RegistryAccess.EMPTY
	override fun problemPath() = ProblemReporter.PathElement { "player" }
	override fun getStringUUID() = "$ID"
	override fun getPlainTextName() = "Player"
	override fun saveWithoutId(output: ValueOutput) = output.putInt("marker", marker)

	companion object {
		val ID = UUID(1, 2)
	}
}

// The constructor of the real one is not the same in every version.
internal class FakeSource : CommandSourceStack(none(), none(), none(), none(), none(), none(), none(), none(), none()) {
	lateinit var fakeServer: FakeServer
	lateinit var messages: MutableList<String>

	override fun getServer(): MinecraftServer = fakeServer
	override fun sendSuccess(message: Supplier<Component>, admins: Boolean) {
		messages.add(message.get().string)
	}
	override fun sendFailure(message: Component) {
		messages.add(message.string)
	}
}

// Every tick thread owns the player on Paper. A fork gives a player without a connection to the thread of the global tick.
private fun owner(task: Runnable): Thread {
	val scheduler = "io.papermc.paper.threadedregions.TickRegionScheduler"
	val type = try {
		Class.forName("$scheduler\$TickThreadRunner")
	} catch (_: ClassNotFoundException) {
		return TickThread(task, "test tick")
	}
	fun Class<*>.field(name: String) = getDeclaredField(name).apply { isAccessible = true }
	val regions = Class.forName("io.papermc.paper.threadedregions.RegionizedServer")
	val thread = type.getConstructor(ThreadGroup::class.java, Runnable::class.java, String::class.java).apply { isAccessible = true }.newInstance(null, task, "test tick") as Thread
	type.field("currentTickingTask").set(thread, regions.field("tickHandle").get(regions.field("INSTANCE").get(null)))
	return thread
}

// Runs action on a thread that owns the player.
internal fun <T> tick(action: () -> T): T {
	val task = FutureTask(action)
	owner(task).start()
	try {
		return task.get(60, SECONDS)
	} catch (e: java.util.concurrent.ExecutionException) {
		throw e.cause!!
	}
}

internal fun until(what: String, condition: () -> Boolean) {
	val end = System.nanoTime() + SECONDS.toNanos(20)
	while (!condition()) {
		assertTrue(System.nanoTime() < end, "still waiting: $what")
		Thread.sleep(2)
	}
}
