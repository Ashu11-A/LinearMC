package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.region.ChunkKey
import io.linearmc.region.LinearRegion
import io.linearmc.save.CoupledSave
import io.linearmc.save.PlayerFiles
import io.papermc.paper.configuration.PaperConfigurations
import com.mojang.serialization.Lifecycle
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import net.minecraft.core.MappedRegistry
import net.minecraft.core.Registry
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.NbtIo
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.players.NameAndId
import net.minecraft.stats.ServerStatsCounter
import net.minecraft.stats.Stats
import net.minecraft.util.datafix.DataFixTypes
import net.minecraft.util.datafix.DataFixers
import net.minecraft.util.worldupdate.RegionStorageUpgrader
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.level.storage.LevelStorageSource
import net.minecraft.world.level.storage.PlayerDataStorage
import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.RegisteredListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.spigotmc.SpigotConfig

/** The calls that the patches add to the server. The plugin has mixins in their place, so this runs only on the forks. */
@EnabledIf("isFork")
@Timeout(120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HookTest {
	@TempDir
	lateinit var folder: Path

	private val events = LinkedBlockingQueue<Any>()
	private val bukkit = Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }

	private fun fake(type: Class<*>, answer: (Method, Array<Any?>) -> Any?) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, method, args -> answer(method, args ?: emptyArray()) }

	@BeforeEach
	fun start() {
		Host.beforeSave {}
		val plugins = fake(PluginManager::class.java) { method, args -> null.also { if (method.name == "callEvent") events.add(args[0]!!) } }
		bukkit.set(null, fake(Server::class.java) { method, _ ->
			when (method.returnType) {
				PluginManager::class.java -> plugins
				Boolean::class.java -> true
				Int::class.java -> 10
				else -> null
			}
		})
	}

	@AfterEach
	fun stop() = bukkit.set(null, null)

	// What one class of the server calls, as Class.method.
	private fun calls(type: String): Set<String> {
		val node = ClassNode().also { node -> javaClass.classLoader.getResourceAsStream("$type.class")!!.use { ClassReader(it).accept(node, 0) } }
		return node.methods.flatMap { it.instructions }.filterIsInstance<MethodInsnNode>().map { "${it.owner.substringAfterLast('/')}.${it.name}" }.toSet()
	}

	@Test
	fun everyHookIsCalled() {
		val expected = mapOf(
			"net/minecraft/world/level/chunk/storage/RegionFileStorage" to
				listOf("startWrite", "count", "name", "exists", "retire", "open", "drain", "close").map { "HostFiles.$it" } + "FolderFlush.flush",
			"net/minecraft/util/worldupdate/RegionStorageUpgrader" to listOf("HostFiles.list", "HostFiles.open", "HostFiles.swap"),
			"net/minecraft/server/MinecraftServer" to listOf("beginStop", "finishStop", "savePlayers", "autoSaveChanged").map { "HostSave.$it" },
			"net/minecraft/server/PlayerAdvancements" to listOf("isReadable", "reader", "writer").map { "PlayerFiles.$it" },
			"net/minecraft/stats/ServerStatsCounter" to listOf("isReadable", "reader", "writer").map { "PlayerFiles.$it" },
			"net/minecraft/world/level/storage/PlayerDataStorage" to
				listOf("PlayerHooks.save", "PlayerHooks.load", "PlayerHooks.replace", "PlayerFiles.quarantine", "PlayerFiles.warnFallback"),
			"net/minecraft/server/players/PlayerList" to listOf("HostSave.save"),
			"net/minecraft/server/level/ServerPlayer" to listOf("HostSave.leave"),
			"net/minecraft/server/level/ServerChunkCache" to listOf("FolderFlush.flushAll"),
			"net/minecraft/server/commands/SaveAllCommand" to listOf("RegionSave.run"),
			"net/minecraft/commands/Commands" to listOf("SaveAllCommand.register"),
			"net/minecraft/server/dedicated/DedicatedServer" to listOf("StartupHost.run"),
			"org/bukkit/craftbukkit/entity/CraftPlayer" to listOf("HostSave.save"),
			"io/papermc/paper/command/PaperCommands" to listOf("BukkitCommand.linear", "BukkitCommand.stats"),
		)
		assertEquals(emptyMap<String, Any>(), expected.mapValues { (type, calls) -> calls - calls(type) }.filterValues { it.isNotEmpty() })
	}

	// --forceUpgrade --recreateRegionFiles on a world with every format, one of them with a chunk that needs a file of its own.
	@Test
	fun recreatedWorldKeepsEveryChunk() {
		Host.cache(2)
		LevelStorageSource.createDefault(folder).createAccess("world").use { access ->
			val region = access.getDimensionPath(Level.OVERWORLD).resolve("region")
			val big = ByteArray(3 shl 20).also(kotlin.random.Random(1)::nextBytes)
			for ((x, format) in Format.entries.withIndex()) {
				Config.force(region, format)
				Host.storage(region).use { storage ->
					for (z in 0 until 40) storage.save(x * 32 + z % 32, z, x * 100 + z)
					if (format == Format.ANVIL) storage.write(ChunkPos(1, 9), chunk(1, 9, 77).apply { putByteArray("big", big) })
				}
			}
			val golden = region.resolve("r.-3.7.b_linear").also(Host::golden)
			val old = LinearRegion(golden, 6).use { file -> keys(-3, 7).filter(file::has).associateWith { file.read(it)!!.readBytes().size } }
			assertTrue(Files.exists(region.resolve("c.1.9.mcc")))
			Config.force(region, null)
			for (recreate in listOf(false, true)) {
				val upgrader = RegionStorageUpgrader.Builder(DataFixers.getDataFixer()).setDataFixType(DataFixTypes.CHUNK).setType("chunk").setFolderName("region").setRecreateRegionFiles(recreate).build(0)
				upgrader.init(Level.OVERWORLD, access)
				upgrader.upgrade()
				Host.storage(region).use { storage ->
					for (x in Format.entries.indices) for (z in 0 until 40) assertEquals(x * 100 + z, storage.load(x * 32 + z % 32, z), "chunk $z of region $x")
					assertEquals(77, storage.load(1, 9))
					assertTrue(big.contentEquals(storage.read(ChunkPos(1, 9))!!.getByteArray("big").get()))
				}
			}
			assertFalse(Files.exists(region.resolveSibling("new_region")))
			val names = region.listDirectoryEntries("r.*").map { it.name }.toSet()
			assertTrue(names.containsAll(setOf("r.0.0.mca", "r.0.1.mca", "r.1.0.linear", "r.1.1.linear")) && "r.1.0.mca" !in names, "$names")
			val now = region.listDirectoryEntries("r.-3.7.*").single { !it.name.endsWith(".swp") }
			LinearRegion(now, 6).use { file -> assertEquals(old.keys, keys(-3, 7).filter(file::has).toSet()) }
		}
	}

	private fun keys(x: Int, z: Int) = (0 until 1024).map { ChunkKey.of(x * 32 + it % 32, z * 32 + it / 32) }

	@Test
	fun swapNeedsANewRegion() {
		val source = Files.createDirectories(folder.resolve("region")).resolve("r.0.0.linear")
		LinearRegion(source, 6).use { it.write(0, ByteBuffer.wrap(ByteArray(10) { 10 })) }
		val before = Files.readAllBytes(source)
		assertFalse(HostFiles.swap(folder.resolve("new_region/r.0.0.linear"), source))
		assertTrue(before.contentEquals(Files.readAllBytes(source)))
	}

	@Test
	fun playerFilesFollowTheCapture() {
		val server = FakeServer.start(folder, Format.LINEAR, true)
		val players = Files.createDirectories(server.storageSource.getLevelPath(LevelResource.PLAYER_DATA_DIR))
		val player = NameAndId(FakePlayer.ID, "Player")
		val file = players.resolve("${FakePlayer.ID}.dat")
		val unfinished = Files.write(players.resolve("${FakePlayer.ID}-123456.dat"), byteArrayOf(1))
		val storage = PlayerDataStorage(server.storageSource, DataFixers.getDataFixer())
		assertFalse(Files.exists(unfinished), "left by an interrupted save")

		NbtIo.writeCompressed(chunk(0, 0, 1), file)
		assertEquals(1, storage.load(player).get().getInt("marker").get())
		val stats = folder.resolve("stats.json")
		val counter = ServerStatsCounter(server, stats)
		counter.setValue(server.players.player, Stats.CUSTOM.get(Stats.JUMP), 5)
		CoupledSave.begin(HostSave.writes(server)!!).use {
			val data = ByteArrayOutputStream().also { out -> NbtIo.writeCompressed(chunk(0, 0, 2), out) }
			CoupledSave.stage(file, null, data.toByteArray())
			assertEquals(2, storage.load(player).get().getInt("marker").get(), "the staged save is newer than the file")
			server.players.player.marker = 3
			storage.save(server.players.player)
			assertEquals(3, server.players.staged())
			assertEquals(1, server.players.written())
			counter.save()
			assertFalse(Files.exists(stats))
			assertTrue(PlayerFiles.isReadable(stats))
		}
		until("the files of the capture") { server.players.written() == 3 && Files.exists(stats) }
		assertTrue("jump" in Files.readString(stats))
		server.end()
	}

	// The event has three names, for the plugins written for older versions. StartupHost sets the listener.
	@Test
	fun flushEventReachesThePlugins() {
		val names = listOf("org.bukkit.event.world", "io.papermc.paper.event.linear", "io.linearmc.horizon.event").map { "$it.LinearRegionFlushCompletedEvent" }
		val lists = names.map { Class.forName(it).getMethod("getHandlerList").invoke(null) as HandlerList }
		val listener = object : Listener {}
		try {
			for (list in lists) list.register(RegisteredListener(listener, { _, _ -> }, EventPriority.NORMAL, allowNull<Plugin>(null), false))
			FolderFlush.setListener(FlushEvents)
			val region = Files.createDirectories(folder.resolve("world/region"))
			LinearRegion(region.resolve("r.0.0.linear"), 6).use {
				it.write(0, ByteBuffer.wrap(ByteArray(10) { 10 }))
				FolderFlush.of(region).flush(true)
			}
			val received = names.map { events.poll(20, TimeUnit.SECONDS) as FlushEvent }
			assertEquals(names.toSet(), received.map { it.javaClass.name }.toSet())
			for (event in received) assertEquals(listOf("world", "region", 1L, 0L), listOf(event.worldName, event.folderType, event.filesFlushed, event.failures))
		} finally {
			FolderFlush.setListener { _, _, _ -> }
			for (list in lists) list.unregister(listener)
		}
	}

	// CanvasMC has its own files, which ConfigFile reads.
	@Test
	fun yamlReachesConfig() {
		assumeTrue(javaClass.classLoader.getResource("io/canvasmc/canvas/WorldConfig.class") == null)
		Host.storage(folder)
		SpigotConfig.config = YamlConfiguration()
		SpigotConfig::class.java.getDeclaredField("CONFIG_FILE").apply { isAccessible = true }.set(null, folder.resolve("spigot.yml").toFile())
		val files = PaperConfigurations.setup(folder.resolve("paper.yml"), folder.resolve("config"), folder, folder.resolve("spigot.yml").toFile())
		files.initializeGlobalConfiguration(Registries)
		files.initializeWorldDefaultsConfiguration(Registries)
		val written = Files.readString(folder.resolve("config/paper-global.yml")) + Files.readString(folder.resolve("config/paper-world-defaults.yml"))
		for (line in listOf("flush-frequency: 10", "flush-max-threads: 1", "save-off-max-duration: 120", "durable-player-data: true", "interval: 20", "format: LINEAR", "compression-level: 6", "crash-on-broken-symlink: true")) {
			assertTrue(line in written, line)
		}
		assertFalse(Regex("(?m)^ *(grid-size|implementation):") in written, "keys that do nothing are not in new files")
		fun effective(name: String, text: String?): Triple<Format, Int, Boolean> {
			val world = Files.createDirectories(folder.resolve(name))
			if (text != null) Files.writeString(world.resolve("paper-world.yml"), "region-format:\n$text")
			files.createWorldConfig(
				PaperConfigurations.createWorldContextMap(world, Level.OVERWORLD.identifier(), PaperConfigurations.SPIGOT_WORLD_DEFAULTS.get(), Registries, MinecraftServer.DEFAULT_GAME_RULES.get()),
			)
			return world.resolve("region").let { Triple(Config.format(it), Config.level(it), Config.haltsOnBrokenLink(it)) }
		}
		assertEquals(Triple(Format.LINEAR, 6, true), effective("new", null))
		assertEquals(Triple(Format.ANVIL, 9, false), effective("anvil", "  format: ANVIL\n  linear:\n    compression-level: 9\n    crash-on-broken-symlink: false\n"))
		assertEquals(Triple(Format.LINEAR, 6, true), effective("old", "  format: B_LINEAR\n  linear:\n    compression-level: 40\n"))
		assertEquals(Format.ANVIL, effective("unknown", "  format: LZMA\n").first)
		for (name in listOf("linear", "Linear", "b_linear", "b-linear", "blinear")) assertEquals(Format.LINEAR, effective("as $name", "  format: $name\n").first, name)
		assertEquals(Format.ANVIL, effective("lower", "  format: anvil\n").first)
		assertEquals(Format.LINEAR, effective("empty", "  format:\n").first)
	}

	// The registries of the game without those of a world, which are empty here.
	private object Registries : RegistryAccess by RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY) {
		private val game = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY)

		@Suppress("UNCHECKED_CAST")
		override fun <E : Any> lookup(key: ResourceKey<out Registry<out E>>): Optional<Registry<E>> =
			game.lookup(key).or { Optional.of(MappedRegistry(key as ResourceKey<out Registry<E>>, Lifecycle.stable())) }
	}

	companion object {
		@JvmStatic
		fun isFork() = listOf("WorldConfiguration\$RegionFormat", "type/RegionFileFormat").any { HookTest::class.java.classLoader.getResource("io/papermc/paper/configuration/$it.class") != null }
	}
}
