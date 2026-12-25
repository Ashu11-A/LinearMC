package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.save.CoupledSave
import java.nio.file.Path
import kotlin.io.path.readBytes
import net.minecraft.nbt.NbtIo
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.storage.RegionFile
import net.minecraft.world.level.chunk.storage.RegionStorageInfo
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode

/** What only the CanvasMC fork has. The adapter is not compiled against it, so the names are looked up. */
@EnabledIf("isFork")
class CanvasTest {
	@TempDir
	lateinit var folder: Path

	private fun read(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

	private fun create(name: String): Any = Class.forName("io.canvasmc.canvas.$name").getConstructor().newInstance()

	// Whether a method of the server, or a lambda in it, calls the adapter.
	private fun calls(type: String, method: String, target: String): Boolean {
		val node = ClassNode().also { node -> javaClass.classLoader.getResourceAsStream("$type.class")!!.use { ClassReader(it).accept(node, 0) } }
		val bodies = node.methods.filter { it.name == method || it.name.startsWith("lambda$$method$") }
		return bodies.flatMap { it.instructions }.filterIsInstance<MethodInsnNode>().any { "${it.owner.substringAfterLast('/')}.${it.name}" == target }
	}

	@Test
	fun everyCanvasHookIsCalled() {
		assertTrue(calls("net/minecraft/server/commands/SaveAllCommand", "saveAllAsync", "RegionSave.run"), "the management protocol calls it too")
		assertTrue(calls("net/minecraft/server/MinecraftServer", "tickChildren", "HostSave.saveRegion"), "World.save")
		assertTrue(calls("io/canvasmc/canvas/WorldConfig", "buildForLevel", "Config.world"), "also at each reload")
		assertTrue(calls("io/canvasmc/canvas/GlobalConfiguration\$Linear", "publish", "Config.publish"))
	}

	// The adapter finds these by name, and without them save-all would leave the global data out.
	@Test
	fun membersOfCanvasAreFound() {
		assertTrue(HostSave.resolved())
		val scheduler = Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler")
		val regions = Class.forName("io.linearmc.server.FoundRegions").declaredConstructors.single().apply { isAccessible = true }.newInstance(scheduler)
		for (name in listOf("saveGlobal", "saveWorld", "saveDragon", "lastSave", "firstSave")) assertNotNull(read(regions, name), name)
	}

	@Test
	fun defaultsOfTheFiles() {
		val world = create("WorldConfig\$RegionFormat")
		assertEquals(listOf("LINEAR", "6", "true"), listOf("format", "compressionLevel", "crashOnBrokenSymlink").map { "${read(world, it)}" })
		val server = create("GlobalConfiguration\$Linear")
		assertEquals(listOf(10L, 1, 120L, true), listOf("flushFrequency", "flushMaxThreads", "saveOffMaxDuration", "durablePlayerData").map { read(server, it) })
		val coupled = read(server, "coupledSave")!!
		assertEquals(listOf(true, 20L), listOf("enabled", "interval").map { read(coupled, it) })
		CoupledSave.configure(false, 20)
		server.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }.invoke(server)
		assertTrue(CoupledSave.isEnabled())
		CoupledSave.configure(false, 20)
	}

	// The storage with our hooks writes what the region file of the server writes without them.
	@Test
	fun anvilFilesAreThoseOfTheServer() {
		Host.beforeSave {}
		Host.cache(256)
		Config.force(folder, Format.ANVIL)
		Host.storage(folder).use { storage ->
			RegionFile(RegionStorageInfo("world", Level.OVERWORLD, "chunk"), folder.resolve("plain.mca"), folder, false).use { plain ->
				for (n in 0 until 300) {
					val pos = ChunkPos(n * 7 % 32, n * 11 % 32)
					storage.save(pos.x(), pos.z(), n)
					val write = plain.`moonrise$startWrite`(chunk(pos.x(), pos.z(), n), pos)
					NbtIo.write(write.input(), write.output())
					write.output().close()
					write.write().run(plain)
				}
			}
		}
		fun content(name: String) = folder.resolve(name).readBytes().also { it.fill(0, 4096, 8192) } // without the times of the chunks
		assertArrayEquals(content("plain.mca"), content("r.0.0.mca"))
	}

	companion object {
		@JvmStatic
		fun isFork() = CanvasTest::class.java.classLoader.getResource("io/canvasmc/canvas/GlobalConfiguration\$Linear.class") != null
	}
}
