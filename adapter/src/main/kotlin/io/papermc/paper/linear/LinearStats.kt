package io.papermc.paper.linear

import io.linearmc.config.Config
import io.linearmc.flush.FolderFlush
import io.linearmc.flush.FolderSnapshot as CoreSnapshot
import java.nio.file.Path
import java.util.Optional

/** The numbers of each storage folder with Linear regions, for other plugins. */
object LinearStats {
	/**
	 * One folder at one moment. [folderKey] is its absolute path, and [folderType] is `region`, `entities` or `poi`.
	 * [reads], [writes] and the averages are always 0, because they are not measured any more. [millisSinceLastFlush] is -1 before the first save.
	 */
	@JvmRecord
	data class FolderSnapshot(
		val folderKey: String, val folderType: String, val worldName: String,
		val reads: Long, val readMicrosAvg: Long, val writes: Long, val writeMicrosAvg: Long, val flushes: Long, val flushMicrosAvg: Long,
		val compressionLevel: Int, val filesFlushed: Long, val failures: Long, val dirtyNow: Int, val rawBytes: Long, val compressedBytes: Long,
		val flushP50Micros: Long, val flushP99Micros: Long, val millisSinceLastFlush: Long,
	)

	@JvmStatic
	fun snapshots(): List<FolderSnapshot> = FolderFlush.snapshots().map { convert(it.key, it.value) }

	/** The numbers of the folder with this absolute path, if it has any. */
	@JvmStatic
	fun snapshot(folderKey: String): Optional<FolderSnapshot> = Optional.ofNullable(FolderFlush.snapshots()[folderKey]?.let { convert(folderKey, it) })

	private fun convert(key: String, stats: CoreSnapshot): FolderSnapshot {
		val folder = Path.of(key)
		val type = "${folder.fileName}".takeIf { it == "entities" || it == "poi" } ?: "region"
		return FolderSnapshot(
			key, type, "${folder.parent?.fileName ?: folder}", 0, 0, 0, 0, stats.files + stats.failures, 0, Config.level(folder), stats.files, stats.failures,
			stats.dirty, stats.rawBytes, stats.storedBytes, stats.p50Micros, stats.p99Micros, stats.idleMillis,
		)
	}
}
