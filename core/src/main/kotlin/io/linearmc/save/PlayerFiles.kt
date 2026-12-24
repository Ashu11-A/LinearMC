package io.linearmc.save

import io.linearmc.region.SafeFiles
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.StringWriter
import java.nio.channels.Channels
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.slf4j.LoggerFactory

/**
 * Replaces player files with one rename, so that each is always whole: the old save or the new one. The content is what the server writes.
 * A save on a tick thread is not forced to disk, because the tick would wait for it. The file system does that a few seconds later.
 */
object PlayerFiles {
	private const val QUARANTINE = "linear-quarantine"
	private val LOG = LoggerFactory.getLogger("LinearMC")
	private val UNFINISHED = Regex("""([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})-\d+\.dat""") // the temporary file of a player save
	@Volatile private var durable = true

	/** The value of `durable-player-data`. */
	@JvmStatic
	fun configure(durable: Boolean) {
		this.durable = durable
	}

	/** Whether player files must go through this object. Coupled saves need it too, because they and the direct saves replace the same files. */
	@JvmStatic
	fun isDurable(): Boolean = durable || CoupledSave.isUsed()

	/** Puts the finished file [tmp] in place of [real] and keeps the previous save as [backup]. Changes nothing when that one cannot be kept. */
	@JvmStatic
	@Throws(IOException::class)
	fun replace(real: Path, tmp: Path, backup: Path) = CoupledSave.direct(real) { place(tmp, it, backup) }

	private fun place(tmp: Path, real: Path, backup: Path?) {
		if (backup != null && Files.exists(real, NOFOLLOW_LINKS)) {
			Files.deleteIfExists(backup)
			try {
				Files.createLink(backup, real)
			} catch (_: Exception) { // not every file system has links
				Files.copy(real, backup, REPLACE_EXISTING, COPY_ATTRIBUTES)
			}
		}
		Files.move(tmp, real, ATOMIC_MOVE)
	}

	// Replaces real, which CoupledSave has locked. The caller syncs the folder, once for all of its files.
	internal fun write(real: Path, backup: Path?, data: ByteArray, force: Boolean) = SafeFiles.uninterrupted {
		Files.createDirectories(real.parent)
		val name = "${real.fileName}"
		// A .dat file gets the temporary name that the server uses, so quarantine finds it after a crash.
		val tmp = if (backup == null) real.resolveSibling("$name.linear-tmp") else Files.createTempFile(real.parent, name.removeSuffix(".dat") + "-", ".dat")
		SafeFiles.stage(tmp, force, { place(it, real, backup) }) { Channels.newOutputStream(it).write(data) }
	}

	/** Opens a statistics or advancements file. It is replaced when the writer closes, unless nothing was written. */
	@JvmStatic
	@Throws(IOException::class)
	fun writer(path: Path, charset: Charset): BufferedWriter = when {
		CoupledSave.isCapturing() -> OnClose(charset) { CoupledSave.stage(path, null, it) }.buffered()
		isDurable() -> OnClose(charset) { data -> CoupledSave.direct(path) { write(it, null, data, force = false) } }.buffered()
		else -> Files.newBufferedWriter(path, charset)
	}

	private class OnClose(private val charset: Charset, private val save: (ByteArray) -> Unit) : StringWriter() {
		override fun close() {
			if (buffer.isNotEmpty()) save("$this".toByteArray(charset))
		}
	}

	/** Reads a statistics or advancements file, from memory while a coupled save of it is not written yet. */
	@JvmStatic
	@Throws(IOException::class)
	fun reader(path: Path, charset: Charset): BufferedReader = CoupledSave.staged(path)?.inputStream()?.bufferedReader(charset) ?: Files.newBufferedReader(path, charset)

	/** Whether [reader] has something to read. */
	@JvmStatic
	fun isReadable(path: Path): Boolean = CoupledSave.staged(path) != null || Files.isRegularFile(path)

	/** Moves the temporary files of interrupted saves in [folder] aside and returns how many there were. Nothing is deleted. */
	@JvmStatic
	fun quarantine(folder: Path): Int {
		if (!durable || !Files.isDirectory(folder)) return 0
		var moved = 0
		try {
			val names = Files.newDirectoryStream(folder).use { files -> files.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.mapNotNull { UNFINISHED.matchEntire("${it.fileName}") } }
			for (name in names) {
				val aside = Files.createDirectories(folder.resolve(QUARANTINE))
				var target = aside.resolve(name.value)
				if (Files.exists(target, NOFOLLOW_LINKS)) target = aside.resolve("${name.value}.${System.currentTimeMillis()}")
				Files.move(folder.resolve(name.value), target)
				moved++
				val player = name.groupValues[1]
				val hint = if (Files.exists(folder.resolve("$player.dat"))) "" else " ($player.dat is missing: this file may hold that player's newest save)"
				LOG.warn("Quarantined orphan player data temp file {} to {}{}", name.value, target, hint)
			}
		} catch (e: Exception) {
			LOG.warn("Player data orphan scan of {} stopped early: {}", folder, e.toString())
		}
		return moved
	}

	/** Reports that a player was loaded from the `.dat_old` file, which the server does in silence. */
	@JvmStatic
	fun warnFallback(player: String, id: Any) =
		LOG.warn("Player data for {} ({}) was read from {}.dat_old: {}.dat was missing or unreadable, so this player resumes from the save before the last one", player, id, id, id)
}
