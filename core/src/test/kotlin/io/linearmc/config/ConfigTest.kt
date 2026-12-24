package io.linearmc.config

import io.linearmc.save.CoupledSave
import io.linearmc.save.PlayerFiles
import java.nio.file.Path
import java.util.function.Consumer
import net.linear.config.LinearFileConfig
import net.linear.config.LinearFormatOverride
import net.linear.config.LinearPolicy
import net.linear.probe.LinearFolderNames
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ConfigTest {
	private val properties = listOf("format", "compression-level", "implementation", "grid-size").map { "linearmc.$it" }
	private val lines = ArrayList<String>()

	// Forgets what the process logged and set before, as a new server does.
	@BeforeEach
	@AfterEach
	fun restart() {
		properties.forEach(System::clearProperty)
		for (name in listOf("logged", "dimensions", "forced")) {
			val state = Config::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null)
			if (state is MutableMap<*, *>) state.clear() else (state as MutableSet<*>).clear()
		}
		publish()
		lines.clear()
	}

	private fun publish(worlds: Map<String, WorldValues> = emptyMap(), values: GlobalValues.() -> Unit = {}) =
		Config.publish(GlobalValues().apply(values), worlds, Consumer(lines::add))

	private fun folder(dimension: String, type: String = "region") = Path.of("/srv/world/dimensions/minecraft/$dimension/$type")

	@Test
	fun `property, forced format, world, server and default win in this order`() {
		val nether = folder("the_nether")
		assertEquals(Format.ANVIL, Config.format(nether))
		assertEquals(6, Config.level(nether))
		publish { format = "LINEAR"; level = 3 }
		assertEquals(Format.LINEAR, Config.format(nether))
		assertEquals(3, Config.level(nether))
		publish(mapOf("minecraft:the_nether" to WorldValues("ANVIL", 9, null))) { format = "LINEAR"; level = 3 }
		assertEquals(Format.ANVIL, Config.format(nether))
		assertEquals(9, Config.level(nether))
		assertEquals(Format.LINEAR, Config.format(null))
		assertEquals(3, Config.level(null))
		Config.force(nether, Format.LINEAR)
		assertEquals(Format.LINEAR, Config.format(nether))
		assertEquals(Format.ANVIL, Config.format(folder("the_nether", "poi")))
		System.setProperty("linearmc.format", "anvil")
		System.setProperty("linearmc.compression-level", " 12 ")
		assertEquals(Format.ANVIL, Config.format(nether))
		assertEquals(12, Config.level(nether))
		System.clearProperty("linearmc.format")
		Config.force(nether, null)
		assertEquals(Format.ANVIL, Config.format(nether))
	}

	@Test
	fun `a dimension keeps its own values when the server file is read again`() {
		val end = folder("the_end")
		Config.world(end.parent, WorldValues("LINEAR", 9, false))
		Config.world(Path.of("/srv/other/dimensions/minecraft/the_end"), WorldValues("ANVIL", null, null))
		publish { format = "ANVIL"; level = 3; haltOnBrokenLink = true }
		for (type in listOf("region", "entities", "poi")) assertEquals(Format.LINEAR, Config.format(folder("the_end", type)))
		assertEquals(Format.LINEAR, Config.format(end.parent))
		assertEquals(9, Config.level(end))
		assertFalse(Config.haltsOnBrokenLink(end))
		val other = Path.of("/srv/other/dimensions/minecraft/the_end/region")
		assertEquals(Format.ANVIL, Config.format(other))
		assertEquals(3, Config.level(other))
		assertTrue(Config.haltsOnBrokenLink(other))
	}

	@Test
	fun `a broken link stops the server unless the file says no`() {
		assertTrue(Config.haltsOnBrokenLink(null))
		publish { haltOnBrokenLink = false }
		assertFalse(Config.haltsOnBrokenLink(folder("overworld")))
	}

	@Test
	fun `B_LINEAR means LINEAR in every place, with one warning`() {
		val nether = folder("the_nether")
		val end = folder("the_end")
		publish(mapOf("minecraft:the_nether" to WorldValues("B_LINEAR", null, null))) { format = " B_LINEAR " }
		Config.world(end.parent, WorldValues("B_LINEAR", null, null))
		for (folder in listOf(null, nether, end)) assertEquals(Format.LINEAR, Config.format(folder))
		publish { format = "ANVIL" }
		System.setProperty("linearmc.format", "b_linear")
		for (folder in listOf(null, nether, end)) assertEquals(Format.LINEAR, Config.format(folder))
		assertEquals(listOf("[region-format] B_LINEAR files are only read now. New files are LINEAR: use that name to remove this warning."), lines)
	}

	@Test
	fun `a bad value takes its fallback and is reported once per process`() {
		repeat(2) {
			publish(mapOf("minecraft:the_nether" to WorldValues("linear", 0, null))) {
				format = "LINEAR"
				level = 3
				flushSeconds = 0
				saveOffSeconds = -1
				coupledSeconds = 0
				compressionWorkers = -1
				longDistanceMatching = -2
			}
		}
		assertEquals(Format.ANVIL, Config.format(folder("the_nether"))) // not the value of the server
		assertEquals(6, Config.level(folder("the_nether")))
		assertEquals(
			listOf(
				LinearPolicy.unknownFormatMessage(),
				LinearPolicy.badLevelMessage(0),
				LinearPolicy.badFrequencyMessage(0),
				"[region-format] linear.save-off-max-duration must be >= 0 (0 disables), got -1. Falling back to 120.",
				"[coupled-save] interval must be >= 1 second, got 0. Falling back to 20.",
				LinearPolicy.badWorkersMessage(-1),
				LinearPolicy.badLdmMessage(-2),
			),
			lines,
		)
	}

	@Test
	fun `flush and save get the values of the server`() {
		assertTrue(PlayerFiles.isDurable())
		assertTrue(CoupledSave.isActive())
		publish { durablePlayers = false; coupledSave = false }
		assertFalse(PlayerFiles.isDurable())
		assertFalse(CoupledSave.isActive())
		for ((threads, width) in listOf(-9 to 1, -1 to 7, 0 to 1, 1 to 1, 4 to 4)) assertEquals(width, Config.threads(threads, 8))
		for ((seconds, effective) in listOf(null to 10L, 1L to 1L, 30L to 30L)) assertEquals(effective, Config.atLeast(1, seconds, 10, "rule"))
		assertEquals(emptyList<String>(), lines)
		assertEquals(10, Config.atLeast(1, 0, 10, "rule"))
	}

	@Test
	fun `settings of the old writers are ignored with one warning`() {
		publish { compressionWorkers = 0; longDistanceMatching = 0 }
		assertEquals(emptyList<String>(), lines)
		System.setProperty("linearmc.grid-size", "16")
		repeat(2) { publish { implementation = "V9"; gridSize = 7; compressionWorkers = 2; longDistanceMatching = 27 } }
		assertEquals(
			listOf(
				"[region-format] These settings do nothing now and can be removed: linear.implementation, linear.grid-size, " +
					"linear.compression-workers, linear.long-distance-matching, -Dlinearmc.grid-size. Linear files are always written as V3.",
			),
			lines,
		)
	}

	// The next two tests compare with the Java core, and go away together with linear-core.
	@Test
	fun `the Java core gives the same values and override lines`() {
		val folder = folder("overworld")
		val formats = listOf(null, "", " ", "BOGUS", "ANVIL", "anvil", "LINEAR", " Linear ", "B_LINEAR", "b_linear")
		val levels = listOf(null, "", " ", "BOGUS", "0", "1", " 9 ", "+9", "22", "23", "-3", "6")
		for (property in formats) for (file in formats) for (force in listOf(null, Format.ANVIL, Format.LINEAR)) {
			compare("linearmc.format", property) {
				LinearFileConfig.setFileValues(file, null)
				LinearFormatOverride.set("$folder", force?.name)
				Config.force(folder, force)
				publish { format = file }
				val expected = LinearPolicy.resolveFormatWithOverride(property, file, LinearPolicy.FALLBACK_FORMAT, "$folder")
				assertEquals("$expected".removePrefix("B_"), Config.format(folder).name, "property $property, forced $force, file $file")
			}
		}
		for (property in levels) for (file in listOf(null, 0, 1, 6, 9, 22, 23, -1)) {
			compare("linearmc.compression-level", property) {
				LinearFileConfig.setFileValues(null, file)
				publish { level = file }
				assertEquals(LinearFileConfig.resolveLevel(), Config.level(folder), "property $property, file $file")
			}
		}
		LinearFormatOverride.clear("$folder")
		LinearFileConfig.setFileValues(null, null)
	}

	private fun compare(property: String, value: String?, check: () -> Unit) {
		restart()
		if (value != null) System.setProperty(property, value)
		check()
		val expected = LinearFileConfig.overrideLineIfNeeded(property).map { it.replace("effective B_LINEAR", "effective LINEAR") }
		assertEquals(expected.stream().toList(), lines.filter { "sysprop" in it })
	}

	@Test
	fun `the Java core finds the same world for a folder`() {
		val folders = listOf(
			"/srv/world/region", "/srv/world/poi", "/srv/world", "/srv/world/DIM-1/region", "/srv/world/DIM1/entities",
			"/srv/world/dimensions/minecraft/the_nether/region", "/srv/world/dimensions/pack/deep/cave/poi", "/srv/world/dimensions/odd/region",
		)
		for (folder in folders) {
			publish(mapOf(LinearFolderNames.worldKey(folder) to WorldValues("LINEAR", 9, null)))
			assertEquals(Format.LINEAR, Config.format(Path.of(folder)), folder)
			assertEquals(9, Config.level(Path.of(folder)), folder)
		}
	}
}
