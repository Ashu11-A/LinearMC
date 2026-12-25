package io.linearmc.horizon

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.region.Regions
import io.linearmc.server.BukkitCommand
import org.bukkit.plugin.java.JavaPlugin

/** The commands. The rest of LinearMC is in the hooks, which work before plugins are enabled and after they are disabled. */
class LinearPlugin : JavaPlugin() {
	override fun onEnable() {
		logger.info(java.lang.String.format("LinearMC: host=%S (generic Paper/Folia/Canvas 26.1-26.3 adapter)", server.name))
		warm()
		val isLinear = Config.format(null) == Format.LINEAR
		logger.info("LinearMC: format=${Config.format(null)} level=${Config.level(null)}" + if (isLinear) "" else " (Linear writes off: set region-format.format or -Dlinearmc.format)")
		if (!isLinear) logger.warning("LinearMC: format is ANVIL — no .linear/.b_linear files will be written.")
		logger.info("LinearMC: storage interception armed (create and exists paths, stop barrier after final save)")
		registerCommand("linear", "Linear region tools (stats, convert, queue)", BukkitCommand.linear())
		registerCommand("linearstats", "Shows Linear region timing stats", BukkitCommand.stats())
	}

	// The server saves its worlds after this, and then the hook of the stop saves the rest.
	override fun onDisable() = FolderFlush.flushAll(true)

	// Now the threads that tick do not have to load classes and native libraries.
	private fun warm() {
		val start = System.nanoTime()
		try {
			Regions.warm()
			logger.info("LinearMC: warmed in ${(System.nanoTime() - start) / 1_000_000}ms, natives ready")
		} catch (e: Exception) {
			logger.warning("LinearMC: could not warm up, natives lazy: $e")
		}
	}
}
