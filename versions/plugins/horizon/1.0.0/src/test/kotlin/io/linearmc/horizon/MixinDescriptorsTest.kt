package io.linearmc.horizon

import io.linearmc.server.mixinhost.HostLoader
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode

/** Applies the mixins to the server of this dev bundle and looks for each hook in the result, as MIXIN-CONTRACT.md lists them. */
class MixinDescriptorsTest {
	private val isRegionHost = javaClass.getResource("/io/papermc/paper/threadedregions/RegionizedServer.class") != null

	// The methods of the server and the hooks that each must call.
	private val hooks = mapOf(
		"net.minecraft.commands.Commands" to listOf("<init>:saveAll"),
		"org.bukkit.craftbukkit.entity.CraftPlayer" to listOf("saveData:save"),
		"net.minecraft.server.dedicated.DedicatedServer" to listOf("initServer:start"),
		"net.minecraft.server.MinecraftServer" to listOf("stopServer:beginStop", if (isRegionHost) "stopPart2:finishStop" else "stopServer:finishStop", "setAutoSave:autoSave", "tickServer:savePlayers"),
		"net.minecraft.server.PlayerAdvancements" to listOf("save:writer", "load:isReadable", "load:reader"),
		"net.minecraft.world.level.storage.PlayerDataStorage" to listOf("<init>:quarantine", "save:save", "save:replace", "load:load", "load:warn"),
		"net.minecraft.server.players.PlayerList" to listOf("remove:save"),
		"net.minecraft.world.level.chunk.storage.RegionFileStorage" to lookups() + listOf(
			"moonrise\$startWrite:startWrite", "moonrise\$startWrite:drain", "moonrise\$finishWrite:drain", "moonrise\$readData:drain", "moonrise\$finishRead:drain",
			"read:drain", "write:drain", "scanChunk:drain", "flush:flush", "close:close",
		),
		"net.minecraft.util.worldupdate.RegionStorageUpgrader" to listOf("getAllChunkPositions:list", "getAllChunkPositions:name", "getAllChunkPositions:open"),
		"net.minecraft.server.commands.SaveAllCommand" to if (isRegionHost) listOf("saveAll:run") else listOf("saveAll:run", "saveAll:saveEverything"),
		"net.minecraft.server.level.ServerChunkCache" to listOf("save:flush"),
		"net.minecraft.server.level.ServerPlayer" to if (isRegionHost) listOf("preChangeDimension:leave", "respawn:leave") else emptyList(),
		"net.minecraft.stats.ServerStatsCounter" to listOf("save:writer", "<init>:isReadable", "<init>:reader"),
	)

	// Before 26.3 the lookup of an existing region has code of its own, and only that one asks whether the file exists.
	private fun lookups(): List<String> {
		val existing = original("RegionFileStorage").methods.single { it.name == "moonrise\$getRegionFileIfExists" }
		val isDelegate = calls(existing).any { it.name == "getRegionFile" }
		val methods = if (isDelegate) listOf("getRegionFile") else listOf("getRegionFile", existing.name)
		return methods.flatMap { method -> listOf("name", "open", "count", "retire").map { "$method:$it" } } + if (isDelegate) "getRegionFile:isRegularFile" else "${existing.name}:exists"
	}

	@Test
	fun everyHookIsInThisServer() {
		val missing = hooks.flatMap { (target, expected) ->
			val found = parse(HostLoader.code(target)).methods.flatMap { method -> calls(method).filter { LINEAR in it.name }.map { "${method.name}:${it.name.substringAfter(LINEAR)}" } }
			(expected - found.toSet()).map { "$target $it" }
		}
		assertEquals(emptyList<String>(), missing)
	}

	// An .mca reader that opens a .linear file destroys it.
	@Test
	fun onlyTheAdapterOpensRegionFiles() {
		for (target in listOf("net.minecraft.world.level.chunk.storage.RegionFileStorage", "net.minecraft.util.worldupdate.RegionStorageUpgrader")) {
			val opened = parse(HostLoader.code(target)).methods.filter { method -> method.instructions.any { it is TypeInsnNode && it.opcode == Opcodes.NEW && it.desc == "net/minecraft/world/level/chunk/storage/RegionFile" } }
			assertEquals(emptyList<String>(), opened.map { "$target ${it.name}" })
		}
	}

	// A coupled save counts on it when chunks are in .mca files.
	@Test
	fun serverForcesAnvilFiles() {
		val file = original("RegionFile")
		for (name in listOf("flush", "close")) assertTrue(file.methods.filter { it.name == name }.flatMap(::calls).any { it.owner == "java/nio/channels/FileChannel" && it.name == "force" }, name)
	}

	@Test
	fun everyMixinHasItsSource() {
		val expected = hooks.keys.map { it.substringAfterLast('.') + "Mixin" }.toSortedSet()
		val folder = Path.of("src/main/java/io/linearmc/horizon/mixins")
		for (name in expected) assertTrue(Files.isRegularFile(folder.resolve("$name.java")), "$name.java is missing")
		assertEquals(expected, Regex("\"(\\w+Mixin)\"").findAll(Files.readString(Path.of("src/main/resources/mixins.linearmc.json"))).map { it.groupValues[1] }.toSortedSet())
	}

	private fun original(name: String) = parse(javaClass.getResourceAsStream("/net/minecraft/world/level/chunk/storage/$name.class")!!.use { it.readBytes() })

	private fun parse(code: ByteArray) = ClassNode().also { ClassReader(code).accept(it, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }

	private fun calls(method: MethodNode) = method.instructions.filterIsInstance<MethodInsnNode>()

	private companion object {
		const val LINEAR = "linear$"
	}
}
