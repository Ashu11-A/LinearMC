package io.linearmc.convert

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.region.Regions
import io.linearmc.region.SafeFiles
import java.nio.file.Files
import java.nio.file.Path
import org.slf4j.LoggerFactory

/** Conversion of a dimension to `.linear` before its world opens. */
object StartupConvert {
	private val LOG = LoggerFactory.getLogger("LinearMC")

	/**
	 * Converts every storage folder of [dimension] that still has an `.mca` region, at the level that [Config] has for it. Call it only when the format of the dimension is Linear.
	 * Returns how many files it converted, or -1 when one failed: then the server must stop, or it would run with a world in two formats.
	 */
	@JvmStatic
	fun run(dimension: Path): Int {
		var converted = 0
		for (folder in SafeFiles.STORAGE.map(dimension::resolve)) try {
			if (!Files.isDirectory(folder) || !hasAnvil(folder)) continue
			val level = Config.level(folder)
			LOG.info("[Linear] Startup conversion: converting {} to {} (level {})...", folder, Format.LINEAR, level)
			val summary = Converter(listOf(folder), From.STARTUP, Format.LINEAR, level, Runtime.getRuntime().availableProcessors(), Retries(folder)).use { it.run() }
			val done = summary.converted
			if (summary.failures.isEmpty() && !summary.cancelled) {
				LOG.info("[Linear] Startup conversion done: {} (converted={}, validated={}, deleted={}, failed=0).", folder, done, done, done)
				converted += done
				continue
			}
			LOG.error(
				"[Linear] Startup conversion PROTECTION HALT: {} file(s) failed in {} after 3 attempts; stopping the server before worlds load (converted={}, validated={}, deleted={}, failed={}).",
				summary.failures.size, folder, done, done, done, summary.failures.size,
			)
			for (file in summary.failures) LOG.error("[Linear] Startup conversion failure: {} -> {} [{}] {}", file.source, file.target, file.step, file.detail)
			return -1
		} catch (e: Exception) {
			LOG.warn("[Linear] Startup conversion: unexpected error converting {}; skipping folder.", folder, e) // its .mca files can still be used
		}
		return converted
	}

	private fun hasAnvil(folder: Path) = Files.newDirectoryStream(folder, "r.*.mca").use { files -> files.any { Regions.NAME.matches("${it.fileName}") } }

	private class Retries(private val folder: Path) : ConvertListener {
		override fun onRetry(source: Path, attempt: Int, reason: String) = LOG.warn("[Linear] Startup conversion: retry {}/3 for {} in {} ({})", attempt, source, folder, reason)
	}
}
