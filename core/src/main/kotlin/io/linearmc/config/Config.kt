package io.linearmc.config

import io.linearmc.flush.FolderFlush
import io.linearmc.region.LinearRegion
import io.linearmc.region.SafeFiles
import io.linearmc.save.CoupledSave
import io.linearmc.save.PlayerFiles
import io.linearmc.save.SaveLease
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer
import kotlin.io.path.invariantSeparatorsPathString
import org.slf4j.LoggerFactory

/** What the file sets for one world. A null field takes the value of the server. */
class WorldValues(@JvmField val format: String?, @JvmField val level: Int?, @JvmField val haltOnBrokenLink: Boolean?)

/** What the file sets for the whole server, one field per key. A null field takes the default. */
class GlobalValues {
	@JvmField var format: String? = null
	@JvmField var level: Int? = null
	@JvmField var haltOnBrokenLink: Boolean? = null
	@JvmField var flushSeconds: Long? = null
	@JvmField var flushThreads: Int? = null
	@JvmField var saveOffSeconds: Long? = null
	@JvmField var durablePlayers: Boolean? = null
	@JvmField var coupledSave: Boolean? = null
	@JvmField var coupledSeconds: Long? = null
	// Accepted so that an old file still loads. They change nothing.
	@JvmField var implementation: String? = null
	@JvmField var gridSize: Int? = null
	@JvmField var compressionWorkers: Int? = null
	@JvmField var longDistanceMatching: Int? = null
}

/**
 * The settings in effect. A system property wins over a forced format, which wins over the values of the world,
 * those of the server and the default.
 */
object Config {
	private const val FORMAT = "linearmc.format"
	private const val LEVEL = "linearmc.compression-level"
	private const val IMPLEMENTATION = "linearmc.implementation"
	private const val GRID_SIZE = "linearmc.grid-size"
	private val LEVELS = 1..22
	private val logged = ConcurrentHashMap.newKeySet<String>()
	private val dimensions = ConcurrentHashMap<Path, Values>()
	private val forced = ConcurrentHashMap<Path, Format>()
	@Volatile private var log = LoggerFactory.getLogger("LinearMC").let { Consumer<String> { line -> it.warn(line) } }
	@Volatile private var server = Values(null, null, null)
	@Volatile private var worlds = emptyMap<String, Values>()

	private class Values(val format: Format?, val level: Int?, val halts: Boolean?)

	/**
	 * Applies the file of the server. The keys of [worlds] are dimension ids, as `minecraft:the_nether`, or folder names.
	 * [log] gets each message once per process.
	 */
	@JvmStatic
	fun publish(global: GlobalValues, worlds: Map<String, WorldValues>, log: Consumer<String>) {
		this.log = log
		val file = WorldValues(global.format, global.level, global.haltOnBrokenLink)
		server = check(file)
		this.worlds = worlds.mapValues { check(it.value) }
		announce(file, server, "server")
		val seconds = atLeast(1, global.flushSeconds, 10, "[region-format] linear.flush-frequency must be >= 1")
		FolderFlush.configure(threads(global.flushThreads ?: 1, Runtime.getRuntime().availableProcessors()), seconds)
		SaveLease.configure(atLeast(0, global.saveOffSeconds, 120, "[region-format] linear.save-off-max-duration must be >= 0 (0 disables)"))
		PlayerFiles.configure(global.durablePlayers ?: true)
		CoupledSave.configure(global.coupledSave ?: true, atLeast(1, global.coupledSeconds, 20, "[coupled-save] interval must be >= 1 second"))
		reportIgnored(global)
	}

	/** Sets the values of one dimension, by its folder. Call it before the dimension opens its storage. */
	@JvmStatic
	fun world(dimension: Path, values: WorldValues) {
		val checked = check(values)
		dimensions[key(dimension)] = checked
		announce(values, checked, "world")
	}

	/** The format of the new files of a storage folder, or of the server when [folder] is null. */
	@JvmStatic
	fun format(folder: Path?): Format = resolve(folder?.let { forced[key(it)] }, find(folder))

	/** The zstd level of a storage folder. */
	@JvmStatic
	fun level(folder: Path?): Int = resolveLevel(find(folder))

	// The level of a conversion. The one that the user asked for replaces the values of the world, but not the property.
	internal fun level(folder: Path, asked: Int?): Int = resolveLevel(if (asked == null) find(folder) else Values(null, asked, null))

	// Tells a user who asked for a level that the property wins, or null when it does not.
	internal fun overrideLine(asked: Int): String? {
		val effective = resolveLevel(Values(null, asked, null))
		return if (effective == asked) null else overrideLine(LEVEL, "$asked", effective, "global")
	}

	/** Whether a region file that is a link to nothing must stop the server. */
	@JvmStatic
	fun haltsOnBrokenLink(folder: Path?): Boolean = find(folder)?.halts ?: server.halts ?: true

	/** Makes one storage folder create its files in [format], until it is called again with null. */
	@JvmStatic
	fun force(folder: Path, format: Format?) {
		if (format == null) forced.remove(key(folder)) else forced[key(folder)] = format
	}

	private fun resolve(forced: Format?, world: Values?) =
		parse(System.getProperty(FORMAT), true) ?: forced ?: world?.format ?: server.format ?: Format.ANVIL

	private fun resolveLevel(world: Values?) =
		System.getProperty(LEVEL)?.trim()?.toIntOrNull()?.takeIf { it in LEVELS } ?: world?.level ?: server.level ?: LinearRegion.LEVEL

	// The values of the world that owns a storage folder. A folder with another name is the dimension itself.
	private fun find(folder: Path?): Values? {
		val path = key(folder ?: return null)
		val dimension = if ("${path.fileName}" in SafeFiles.STORAGE) path.parent else path
		return dimensions[dimension] ?: worlds[id(dimension)]
	}

	private fun key(path: Path) = path.toAbsolutePath().normalize()

	// As minecraft:the_nether for <level>/dimensions/minecraft/the_nether, and the folder name in any other place.
	private fun id(dimension: Path): String {
		val path = dimension.invariantSeparatorsPathString
		val id = path.substringAfterLast("/dimensions/", "")
		if ('/' in id) return id.replaceFirst('/', ':')
		return when (val name = path.substringAfterLast('/')) {
			"DIM-1" -> "minecraft:the_nether"
			"DIM1" -> "minecraft:the_end"
			else -> name
		}
	}

	// Null only when text is null or unknown. A name in the file must have the exact case; a property may have any.
	private fun parse(text: String?, ignoreCase: Boolean): Format? {
		val name = text?.trim() ?: return null
		if (name.equals("B_LINEAR", ignoreCase)) {
			say("[region-format] B_LINEAR files are only read now. New files are LINEAR: use that name to remove this warning.")
			return Format.LINEAR
		}
		return Format.entries.find { it.name.equals(name, ignoreCase) }
	}

	// A bad value takes the documented fallback here, and not the value of the server.
	private fun check(values: WorldValues): Values {
		var format = parse(values.format, false)
		if (format == null && values.format != null) {
			format = Format.ANVIL
			say("[region-format] Unknown region format, expected ANVIL, LINEAR or B_LINEAR. Falling back to ANVIL.")
		}
		var level = values.level
		if (level != null && level !in LEVELS) {
			say("[region-format] linear.compression-level must be 1-22, got $level. Falling back to 6.")
			level = LinearRegion.LEVEL
		}
		return Values(format, level, values.haltOnBrokenLink)
	}

	// A negative number of threads counts back from the number of cores.
	internal fun threads(value: Int, cores: Int) = maxOf(1, if (value < 0) cores + value else value)

	internal fun atLeast(minimum: Long, value: Long?, default: Long, rule: String): Long {
		if (value == null || value >= minimum) return value ?: default
		say("$rule, got $value. Falling back to $default.")
		return default
	}

	private fun announce(file: WorldValues, values: Values, scope: String) {
		announce(FORMAT, file.format, resolve(null, values), scope)
		announce(LEVEL, file.level, resolveLevel(values), scope)
	}

	private fun announce(property: String, file: Any?, effective: Any, scope: String) {
		if ((System.getProperty(property) ?: return).trim() != "$file") say(overrideLine(property, file, effective, scope))
	}

	private fun overrideLine(property: String, file: Any?, effective: Any, scope: String) =
		"[region-format] sysprop $property=${System.getProperty(property)} overrides file $file -> effective $effective ($scope)"

	private fun reportIgnored(global: GlobalValues) {
		val workers = atLeast(0, global.compressionWorkers?.toLong(), 0, "[region-format] linear.compression-workers must be >= 0")
		val matching = atLeast(0, global.longDistanceMatching?.toLong(), 0, "[region-format] linear.long-distance-matching must be >= 0")
		val ignored = listOfNotNull(
			"linear.implementation".takeIf { global.implementation != null },
			"linear.grid-size".takeIf { global.gridSize != null },
			"linear.compression-workers".takeIf { workers > 0 },
			"linear.long-distance-matching".takeIf { matching > 0 },
			"-D$IMPLEMENTATION".takeIf { System.getProperty(IMPLEMENTATION) != null },
			"-D$GRID_SIZE".takeIf { System.getProperty(GRID_SIZE) != null },
		)
		if (ignored.isEmpty()) return
		say("[region-format] These settings do nothing now and can be removed: ${ignored.joinToString()}. Linear files are always written as V3.")
	}

	private fun say(line: String) {
		if (logged.add(line)) log.accept(line)
	}
}
