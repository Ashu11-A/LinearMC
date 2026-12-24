package probe

import java.io.File
import java.util.jar.JarFile
import kotlin.time.Duration.Companion.seconds
import org.bukkit.plugin.java.JavaPlugin

/**
 * A plugin that carries its own, newer Kotlin library. On enable it checks that every library class it
 * sees is its own copy, runs some library code, and names the Kotlin that the server itself has.
 * scripts/kotlin-plugin-smoke.sh reads the "KotlinProbe:" lines.
 */
class KotlinProbe : JavaPlugin() {
	override fun onEnable() {
		val self = File(javaClass.protectionDomain.codeSource.location.toURI())
		val loader = javaClass.classLoader
		var own = 0
		val foreign = sortedSetOf<String>()
		val broken = sortedSetOf<String>()
		JarFile(self).use { jar ->
			for (entry in jar.entries()) {
				val name = entry.name
				if (!name.startsWith("kotlin/") || !name.endsWith(".class")) continue
				val type = name.removeSuffix(".class").replace('/', '.')
				try {
					val source = Class.forName(type, false, loader).protectionDomain.codeSource?.location
					if (source != null && File(source.toURI()) == self) own++ else foreign += "$type from ${source?.path?.substringAfterLast('/')}"
				} catch (e: Throwable) {
					broken += "$type: $e"
				}
			}
		}
		val shipped = runCatching {
			val type = Class.forName("kotlin.KotlinVersion", true, server.javaClass.classLoader)
			"${type.getField("CURRENT").get(null)} from ${type.protectionDomain.codeSource?.location?.path?.substringAfterLast('/')}"
		}.getOrElse { "none" }
		logger.info("KotlinProbe: plugin=${KotlinVersion.CURRENT} server=$shipped")
		logger.info("KotlinProbe: library classes own=$own foreign=${foreign.size} broken=${broken.size}")
		(foreign.take(5) + broken.take(5)).forEach { logger.warning("KotlinProbe: $it") }
		val works = sequence { var n = 1; while (true) { yield(n); n *= 2 } }.take(5).toList() == listOf(1, 2, 4, 8, 16) &&
			Regex("(?<x>\\d+)").find("r.12")?.groups?.get("x")?.value == "12" &&
			buildMap { put("a", 90.seconds) }.getValue("a").toString() == "1m 30s"
		logger.info("KotlinProbe: " + if (works && own > 0 && foreign.isEmpty() && broken.isEmpty()) "OK" else "FAILED")
	}
}
