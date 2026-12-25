package io.linearmc.server

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.convert.StartupConvert
import io.linearmc.flush.FolderFlush
import io.linearmc.region.Regions
import io.papermc.paper.configuration.PaperConfigurations
import java.nio.file.Files
import java.nio.file.Path
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.world.level.Level
import org.slf4j.LoggerFactory

/** What happens before the server loads plugins and opens worlds. */
object StartupHost {
	private val LOG = LoggerFactory.getLogger("LinearMC")
	private val isCanvas = try {
		Class.forName("io.canvasmc.canvas.WorldConfig", false, javaClass.classLoader)
		true
	} catch (_: ClassNotFoundException) {
		false
	}

	/** Converts every dimension whose format is Linear. Returns false when the start must end here: a file cannot be converted, or the server is stopping. */
	@JvmStatic
	fun run(server: MinecraftServer): Boolean {
		Regions.setAnvil(AnvilStore)
		FolderFlush.setListener(FlushEvents)
		LOG.info("Jobs were lost on restart. Start them again (0).\nYour old files are still there. Nothing changed.")
		var converted = 0
		for (stem in server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).registryKeySet()) {
			if (!server.isRunning) return false
			val key = Registries.levelStemToLevel(stem)
			val dimension = server.storageSource.getDimensionPath(key)
			// Reading its values would create the folder, and then the server takes it for a world.
			if (!Files.isDirectory(dimension) || !publish(server, key, dimension) || Config.format(dimension.resolve("region")) != Format.LINEAR) continue
			val count = StartupConvert.run(dimension)
			if (count < 0) {
				server.halt(false)
				return false
			}
			converted += count
		}
		if (converted > 0 && ConfigFile.isPlugin) LOG.warn(
			"[Linear] {} region file(s) were converted to Linear on this boot. Before removing LinearMC run '/linear convert <world> --to-mca --execute' for every world. Keep backups.",
			converted,
		)
		return true
	}

	// Gives Config the values of a dimension. A fork does that when the world opens, which is too late here. Returns false when they cannot be read.
	private fun publish(server: MinecraftServer, key: ResourceKey<Level>, dimension: Path): Boolean {
		if (ConfigFile.isPlugin) return true
		try {
			if (isCanvas) ConfigFile.world(dimension, Path.of("config/canvas-worlds.yml"))
			else server.paperConfigurations.createWorldConfig(
				PaperConfigurations.createWorldContextMap(
					dimension, key.identifier(), PaperConfigurations.SPIGOT_WORLD_DEFAULTS.get(), server.registryAccess(), MinecraftServer.DEFAULT_GAME_RULES.get(),
				),
			)
			return true
		} catch (e: Exception) {
			LOG.warn("[Linear] Startup conversion: could not read world config for {}, skipping (treating as ANVIL).", dimension, e)
			return false
		}
	}
}
