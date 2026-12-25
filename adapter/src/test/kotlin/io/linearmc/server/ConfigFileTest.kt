package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.config.GlobalValues
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ConfigFileTest {
	@TempDir
	lateinit var folder: Path

	private val shipped = Path.of("../versions/plugins/horizon/1.0.0/src/plugin/resources/config.yml")

	@AfterEach
	fun reset() = Config.publish(GlobalValues(), emptyMap()) {}

	private fun load(text: String) {
		folder.resolve("config.yml").writeText(text)
		ConfigFile.load(folder, null)
	}

	private fun format(world: String) = Config.format(Path.of("/srv/world/dimensions/minecraft/$world/region"))

	private fun level(world: String) = Config.level(Path.of("/srv/world/dimensions/minecraft/$world/poi"))

	@Test
	fun firstStartWritesTheShippedFile() {
		val plugin = folder.resolve("plugins/LinearMC")
		ConfigFile.load(plugin, Files.newInputStream(shipped))
		assertEquals(shipped.readText(), plugin.resolve("config.yml").readText())
		assertEquals(Format.LINEAR, Config.format(null))
		assertEquals(6, Config.level(null))
		plugin.resolve("config.yml").writeText("region-format: {format: ANVIL}")
		ConfigFile.load(plugin, Files.newInputStream(shipped))
		assertEquals(Format.ANVIL, Config.format(null))
	}

	@Test
	fun valuesOfAWorldWin() {
		load(
			"""
			region-format:
			  format: LINEAR
			  linear: {compression-level: 4, crash-on-broken-symlink: false}
			worlds:
			  "minecraft:the_nether": {format: ANVIL}
			  "minecraft:the_end": {compression-level: 9}
			  arena.v1: {format: ANVIL}
			""".trimIndent(),
		)
		assertEquals(listOf(Format.ANVIL, Format.LINEAR, Format.LINEAR), listOf("the_nether", "the_end", "overworld").map(::format))
		assertEquals(listOf(4, 9, 4), listOf("the_nether", "the_end", "overworld").map(::level))
		assertEquals(Format.ANVIL, Config.format(Path.of("/srv/arena.v1/region")))
		assertFalse(Config.haltsOnBrokenLink(null))
	}

	@Test
	fun oldAndBadValues() {
		load("region-format: {format: B_LINEAR, linear: {implementation: V2, grid-size: 16, log-flush-batches: true}}")
		assertEquals(Format.LINEAR, Config.format(null))
		load("region-format: {format: LINEAR, linear: {compression-level: 40}}\nworlds: {'minecraft:the_end': {format: }}")
		assertEquals(6, Config.level(null))
		assertEquals(Format.ANVIL, format("the_end"))
		for (text in listOf("region-format: {format: }", "region-format: {format: linear}", "region-format:", "", "\tnot yaml: [")) {
			load(text)
			assertEquals(Format.ANVIL, Config.format(null), text)
			assertTrue(Config.haltsOnBrokenLink(null))
		}
	}

	@Test
	fun canvasFiles() {
		val defaults = folder.resolve("canvas-worlds.yml")
		fun world(name: String, patch: String?): Path {
			val dimension = Files.createDirectories(folder.resolve(name))
			if (patch != null) dimension.resolve("canvas-patch.yml").writeText(patch)
			ConfigFile.world(dimension, defaults)
			return dimension.resolve("region")
		}
		val fresh = world("fresh", null)
		assertEquals(Format.LINEAR, Config.format(fresh))
		assertEquals(6, Config.level(fresh))
		defaults.writeText("chunks: 1\nregion-format: {format: LINEAR, compression-level: 3}")
		assertEquals(3, Config.level(world("empty", "")))
		val patched = world("patched", "region-format: {format: ANVIL}")
		assertEquals(Format.ANVIL, Config.format(patched))
		assertEquals(3, Config.level(patched))
		for (name in listOf("linear", "Linear", "b_linear")) assertEquals(Format.LINEAR, Config.format(world("patched-$name", "region-format: {format: $name}")))
		defaults.writeText("region-format: {format: linear}")
		assertEquals(Format.LINEAR, Config.format(world("lowercase", null)))
		assertEquals(Format.ANVIL, Config.format(world("unknown", "region-format: {format: V9}")))
		assertEquals(Format.ANVIL, Config.format(world("blank", "region-format: {format: }")))
		for ((n, text) in listOf("region-format: [", "- a", "region-format: 3").withIndex()) assertThrows(IOException::class.java) { world("bad$n", text) }
	}
}
