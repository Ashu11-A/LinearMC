package io.linearmc.command

import io.linearmc.config.Config
import io.linearmc.flush.FolderFlush
import io.linearmc.flush.FolderSnapshot
import io.linearmc.save.CoupledSave
import java.nio.file.Path
import java.util.Locale

// The panel of /linearstats and /linear stats: one line per storage folder, with the color codes of the chat.
internal object StatsView {
	private const val RED = "§c"
	private const val YELLOW = "§e"
	private const val GREEN = "§a"
	private const val BLUE = "§9"
	private const val GRAY = "§7"
	private const val GOLD = "§6"
	private const val RESET = "§r"

	private class Row(path: String, val stats: FolderSnapshot) {
		val folder: Path = Path.of(path)
		val dimension: Path = folder.parent ?: folder
		val world = "${dimension.fileName ?: dimension}"
		val type = when ("${folder.fileName}") { "entities" -> "ent"; "poi" -> "poi"; else -> "reg" }
	}

	fun lines(filter: String?, snapshots: Map<String, FolderSnapshot> = FolderFlush.snapshots()): List<String> {
		val rows = snapshots.filterKeys { filter == null || filter in it }.map { Row(it.key, it.value) }.sortedWith(compareBy({ it.world }, { it.dimension }, { it.type }))
		if (rows.isEmpty()) return listOf(GRAY + HelpText.EMPTY + RESET)
		val lines = arrayListOf("${GOLD}Linear stats (${rows.size} folders)${if (filter == null) "" else " filter=$filter"}$RESET")
		for (world in rows.groupBy { it.dimension }.values) {
			val newest = world.map { it.stats.idleMillis }.filter { it >= 0 }.minOrNull() ?: -1
			world.mapTo(lines) { line(it, newest) }
		}
		lines.add(totals(rows.map { it.stats }))
		return lines
	}

	private fun line(row: Row, newest: Long): String = row.stats.run {
		"$BLUE${row.world.take(8)} L${Config.level(row.folder)}$GRAY ${row.type}" +
			"${color(dirty.toLong(), 51, 257)} d$dirty/${FolderFlush.LIMIT}${color(failures, 1, 2)} f$failures" +
			"${color(p99Micros, 100_000, 500_001)} p99 ${micros(p99Micros)}${saved(rawBytes, storedBytes)}" +
			"$BLUE ${millis(idleMillis)} W${millis(newest)} hit $hits/${hits + misses}" +
			"$RED${count(" q", quarantines)}${count(" c", conflicts)}${count(" o", rejects)}$RESET"
	}

	private fun totals(all: List<FolderSnapshot>): String {
		val failures = all.sumOf { it.failures }
		val hits = all.sumOf { it.hits }
		return "${GOLD}TOTALS ${BLUE}files=${all.sumOf { it.files }}${color(failures, 1, 2)} fail=$failures" +
			"${saved(all.sumOf { it.rawBytes }, all.sumOf { it.storedBytes })}$BLUE ${all.size} folders cache-hits=$hits cache-misses=${all.sumOf { it.misses }}" +
			count(" oversized=", all.sumOf { it.rejects }) + count(" quarantined=", all.sumOf { it.quarantines }) + count(" conflicts=", all.sumOf { it.conflicts }) +
			count(" coupled-withheld=", if (CoupledSave.isEnabled()) CoupledSave.withheld().toLong() else 0) + RESET
	}

	private fun count(label: String, number: Long) = if (number > 0) "$label$number" else ""

	private fun color(value: Long, warn: Long, critical: Long) = if (value >= critical) RED else if (value >= warn) YELLOW else GREEN

	// How much smaller the files are than the chunks in them.
	private fun saved(raw: Long, stored: Long): String {
		if (raw <= 0) return "$GRAY na"
		val percent = if (stored >= raw) 0 else (raw - stored) * 100 / raw
		return "${if (percent == 0L) RED else if (percent in 25..70) GREEN else YELLOW} $percent%"
	}

	private fun micros(time: Long): String = when {
		time < 1000 -> "${time}us"
		time < 1_000_000 -> String.format(Locale.ROOT, "%.1fms", time / 1e3)
		else -> String.format(Locale.ROOT, "%.2fs", time / 1e6)
	}

	fun millis(time: Long): String = when {
		time < 0 -> "never"
		time < 1000 -> "${time}ms"
		time < 60_000 -> String.format(Locale.ROOT, "%.1fs", time / 1e3)
		else -> "${time / 60_000}m ${time % 60_000 / 1000}s"
	}
}
