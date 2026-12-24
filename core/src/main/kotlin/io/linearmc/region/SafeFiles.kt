package io.linearmc.region

import io.linearmc.flush.FolderFlush
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory

// Why a file is copied aside: its bytes could not be read, or no writer exists for its layout any more.
internal enum class Aside(val folder: String, val label: String) {
	CONFLICT("linear-conflicts", "conflict"),
	PUMPKIN("linear-legacy", "pumpkin"),
}

// Changes to files. After a crash at any point, a file is either the old one or the new one.
internal object SafeFiles {
	private val LOG = LoggerFactory.getLogger("LinearMC")
	val STORAGE = setOf("region", "entities", "poi")
	private val warned = AtomicBoolean()

	// Called before each step of replace. DurabilityTest makes one of them fail.
	@Volatile var step: (String) -> Unit = {}

	// Writes a new file beside target, which place renames over target once it is on disk.
	inline fun replace(target: Path, place: (Path) -> Unit = { move(it, target) }, write: (FileChannel) -> Unit) = stage(target.resolveSibling("${target.fileName}.tmp"), true, place, write)

	// Writes tmp, which place then renames. With force it is on disk by then. Nothing is left of it after a failure.
	inline fun stage(tmp: Path, force: Boolean, place: (Path) -> Unit, write: (FileChannel) -> Unit) {
		try {
			step("open")
			FileChannel.open(tmp, CREATE, WRITE, TRUNCATE_EXISTING).use {
				step("write")
				write(it)
				if (force) {
					step("force")
					it.force(true)
				}
			}
			step("move")
			place(tmp)
		} catch (e: Throwable) {
			try {
				Files.deleteIfExists(tmp)
			} catch (other: IOException) {
				e.addSuppressed(other)
			}
			throw e
		}
	}

	// Runs action without the interrupt of this thread, which would close the FileChannel in use, and sets it again afterwards.
	inline fun <T> uninterrupted(action: () -> T): T {
		val interrupted = Thread.interrupted()
		try {
			return action()
		} finally {
			if (interrupted) Thread.currentThread().interrupt()
		}
	}

	// Renames source, already on disk, over target.
	fun move(source: Path, target: Path) {
		rename(source, target)
		sync(target.toAbsolutePath().parent)
	}

	// Like move, but only sync makes it last.
	fun rename(source: Path, target: Path) {
		try {
			Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
		} catch (_: AtomicMoveNotSupportedException) {
			Files.move(source, target, REPLACE_EXISTING)
		}
	}

	fun force(path: Path) = FileChannel.open(path, WRITE).use { it.force(true) }

	// Makes renames and deletes in folder durable. Some systems refuse this, and then the file system decides when they are.
	fun sync(folder: Path) = uninterrupted {
		try {
			step("sync")
			FileChannel.open(folder).use { it.force(true) }
		} catch (e: IOException) {
			if (warned.compareAndSet(false, true)) LOG.warn("Cannot sync folder {} ({}). Logged once.", folder, e.toString())
		}
	}

	// Copies path aside under a name made of its time and size, so a second call for the same content does nothing.
	fun preserve(path: Path, why: Aside): Path {
		val name = "${path.fileName}.${why.label}-${Files.getLastModifiedTime(path).toMillis()}-${Files.size(path)}"
		val copy = aside(path, why).resolve(name)
		if (Files.exists(copy)) return copy
		Files.createDirectories(copy.parent)
		replace(copy) { Files.copy(path, Channels.newOutputStream(it)) }
		return copy
	}

	// Moves a region file that cannot be read aside, with its swap or its .mcc files. Overwrites nothing there.
	// When one file cannot be moved, the others go back.
	fun setAside(path: Path): Path {
		val swap = path.resolveSibling("${path.fileName}.swp")
		val files = (listOf(path, swap) + externals(path)).filter(Files::exists)
		val main = "${files.first().fileName}"
		val folder = aside(path, Aside.CONFLICT)
		val name = "$main.conflict-${Files.getLastModifiedTime(files.first()).toMillis()}-${Files.size(files.first())}"
		var target = name
		fun target(file: Path) = "${file.fileName}".let { folder.resolve(target + if (it.startsWith(main)) it.removePrefix(main) else ".$it") }
		var number = 1
		while (files.any { Files.exists(target(it)) }) target = "$name-${number++}"
		Files.createDirectories(folder)
		val moved = ArrayList<Path>()
		try {
			for (file in files.asReversed()) {
				Files.move(file, target(file))
				moved.add(file)
			}
		} catch (e: IOException) {
			for (file in moved) try {
				Files.move(target(file), file)
			} catch (other: IOException) {
				e.addSuppressed(other)
			}
			throw e
		}
		sync(folder)
		sync(path.toAbsolutePath().parent)
		FolderFlush.of(path.toAbsolutePath().parent).stats.conflict()
		return target(files.first())
	}

	// The .mcc files with the chunks of an .mca that are too big for it.
	fun externals(path: Path): List<Path> {
		val name = "${path.fileName}".split('.')
		if (name.last() != "mca") return emptyList()
		return (0 until 1024).map { path.resolveSibling("c.${name[1].toInt() * 32 + (it and 31)}.${name[2].toInt() * 32 + (it shr 5)}.mcc") }.filter(Files::exists)
	}

	// Changes whenever a region file or its swap does. A rename keeps it.
	fun stamp(path: Path): String = listOf(path, path.resolveSibling("${path.fileName}.swp")).joinToString { file ->
		try {
			Files.readAttributes(file, BasicFileAttributes::class.java).run { "${size()} ${lastModifiedTime()} ${fileKey()}" }
		} catch (_: NoSuchFileException) {
			"absent"
		}
	}

	// Beside a storage folder of a world, so that no region scan sees it and backups of the world have it. Inside any other folder.
	private fun aside(path: Path, why: Aside): Path {
		val folder = path.toAbsolutePath().parent
		val name = folder.fileName?.toString()
		return if (name in STORAGE) folder.resolveSibling(why.folder).resolve(name!!) else folder.resolve(why.folder)
	}

	// Renames a region file of 0 bytes: it holds no region, and replacing it in silence would hide a write that never reached the disk.
	fun quarantine(path: Path) {
		try {
			if (Files.size(path) != 0L) return
		} catch (_: NoSuchFileException) {
			return
		}
		val target = path.resolveSibling("${path.fileName}.corrupt-${System.currentTimeMillis()}")
		move(path, target)
		FolderFlush.of(path.toAbsolutePath().parent).stats.quarantined()
		LOG.error("{} is empty (0 bytes) and was renamed to {}. Its chunks will generate again unless you restore a backup.", path, target.fileName)
	}
}
