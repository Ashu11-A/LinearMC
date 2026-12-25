package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.GlobalValues
import io.linearmc.config.WorldValues
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** Reads the settings from the files that the server does not read by itself. [Config] checks them. */
object ConfigFile {
	private val LOG = LoggerFactory.getLogger("LinearMC")

	// Whether the settings are those of the plugin, and not in the files of a fork.
	@Volatile
	internal var isPlugin = false
		private set

	/**
	 * Applies the `config.yml` of the plugin in [folder], after it copies [defaults] there when there is none. Call it before the server starts.
	 * With a file that cannot be read every setting has its default, and new regions are `.mca` files.
	 */
	@JvmStatic
	fun load(folder: Path, defaults: InputStream?) {
		isPlugin = true
		val root = try {
			val file = folder.resolve("config.yml")
			defaults?.use {
				if (Files.notExists(file)) {
					Files.createDirectories(folder)
					Files.copy(it, file)
				}
			}
			read(file)
		} catch (e: Exception) {
			LOG.error("LinearMC: could not read config.yml, so new regions are .mca files", e)
			emptyMap<Any, Any>()
		}
		val format = root.part("region-format")
		val linear = format.part("linear")
		val coupled = linear.part("coupled-save")
		val global = GlobalValues()
		global.format = format.text("format")
		global.level = linear.number("compression-level")?.toInt()
		global.haltOnBrokenLink = linear.flag("crash-on-broken-symlink")
		global.flushSeconds = linear.number("flush-frequency")?.toLong()
		global.flushThreads = linear.number("flush-max-threads")?.toInt()
		global.saveOffSeconds = linear.number("save-off-max-duration")?.toLong()
		global.durablePlayers = linear.flag("durable-player-data")
		global.coupledSave = coupled.flag("enabled")
		global.coupledSeconds = coupled.number("interval")?.toLong()
		global.implementation = linear.text("implementation")
		global.gridSize = linear.number("grid-size")?.toInt()
		global.compressionWorkers = linear.number("compression-workers")?.toInt()
		global.longDistanceMatching = linear.number("long-distance-matching")?.toInt()
		val worlds = root.part("worlds")
		Config.publish(global, worlds.keys.associate { id -> "$id" to worlds.part(id).let { values(it, it.text("format")) } }, LOG::warn)
	}

	/**
	 * Applies the values of one dimension on Canvas, which are needed before its world exists: those of its `canvas-patch.yml`, and then those of [defaults].
	 * Throws when one of the files cannot be read. Then nothing may be converted.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun world(dimension: Path, defaults: Path) {
		val format = section(defaults) + section(dimension.resolve("canvas-patch.yml"))
		// Canvas takes the name in any case, and the world must open with the same format.
		Config.world(dimension, values(format, (format.text("format") ?: "LINEAR").uppercase()))
	}

	private fun section(file: Path): Map<*, *> {
		if (Files.notExists(file)) return emptyMap<Any, Any>()
		val section = read(file)["region-format"] ?: return emptyMap<Any, Any>()
		return section as? Map<*, *> ?: throw IOException("region-format is not a section in $file")
	}

	private fun read(file: Path): Map<*, *> {
		val root = try {
			file.toFile().reader().use { Yaml(SafeConstructor(LoaderOptions())).load<Any?>(it) } ?: return emptyMap<Any, Any>()
		} catch (e: RuntimeException) {
			throw IOException("$file is not valid YAML", e)
		}
		return root as? Map<*, *> ?: throw IOException("$file has no keys")
	}

	private fun values(world: Map<*, *>, format: String?) = WorldValues(format, world.number("compression-level")?.toInt(), null)

	private fun Map<*, *>.part(key: Any?) = this[key] as? Map<*, *> ?: emptyMap<Any, Any>()

	// A key without a value is a mistake, and not the same as no key.
	private fun Map<*, *>.text(key: String) = if (containsKey(key)) "${this[key] ?: ""}" else null

	private fun Map<*, *>.number(key: String) = this[key] as? Number

	private fun Map<*, *>.flag(key: String) = this[key] as? Boolean
}
