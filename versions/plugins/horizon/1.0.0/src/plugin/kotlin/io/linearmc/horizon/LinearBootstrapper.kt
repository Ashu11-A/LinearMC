package io.linearmc.horizon

import io.linearmc.server.ConfigFile
import io.papermc.paper.plugin.bootstrap.BootstrapContext
import io.papermc.paper.plugin.bootstrap.PluginBootstrap

/** Loads the settings before the server starts, because it converts worlds before it enables plugins. */
@Suppress("UnstableApiUsage")
class LinearBootstrapper : PluginBootstrap {
	override fun bootstrap(context: BootstrapContext) {
		context.logger.info("LinearMC Horizon plugin BOOTSTRAP init")
		ConfigFile.load(context.dataDirectory, javaClass.classLoader.getResourceAsStream("config.yml"))
	}
}
