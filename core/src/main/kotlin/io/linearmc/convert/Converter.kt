package io.linearmc.convert

import io.linearmc.config.Format
import io.linearmc.flush.FolderFlush
import io.linearmc.layout.Bucket
import io.linearmc.layout.BucketCodec
import io.linearmc.layout.BucketLayout
import io.linearmc.region.ChunkKey
import io.linearmc.region.Envelope
import io.linearmc.region.LinearRegion
import io.linearmc.region.Regions
import io.linearmc.region.SafeFiles
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory

/** The steps of one file, in order, and the two other ways it can end. */
enum class Step { CONVERTED, VALIDATED, DELETED, SKIPPED, FAILED }

class FileResult(@JvmField val source: Path, @JvmField val target: Path, @JvmField val step: Step, @JvmField val detail: String)

/** Follows a conversion. Every call can come from several threads at once. */
interface ConvertListener {
	/** Asked before each file. It may wait while the conversion is paused. False ends the conversion after the files that already began. */
	fun proceed(): Boolean = true

	fun onFile(result: FileResult) {}

	fun onRetry(source: Path, attempt: Int, reason: String) {}
}

/** Totals of a run. The files in [failures] are all still there. */
class Summary(@JvmField val converted: Int, @JvmField val failures: List<FileResult>, @JvmField val cancelled: Boolean)

/**
 * Converts every region of [folders] to `.linear` or `.mca`. Creating one reserves the folders until [close]; it throws when another conversion has one of them.
 * A source is deleted only after its new file was read back with the same chunks and times.
 */
class Converter @Throws(IOException::class) constructor(
	private val folders: List<Path>,
	private val from: From,
	private val to: Format,
	level: Int,
	threads: Int,
	private val listener: ConvertListener,
) : AutoCloseable {
	private val level = if (level in 1..22) level else LinearRegion.LEVEL
	private val threads = threads.coerceIn(1, 4) // more would only add seeks and memory
	private val keys = folders.map { it.toAbsolutePath().normalize() }
	@Volatile private var cancelled = false

	init {
		synchronized(CLAIMED) {
			keys.find { it in CLAIMED }?.let { throw IOException("conversion already running for $it") }
			CLAIMED.addAll(keys)
		}
	}

	override fun close() {
		synchronized(CLAIMED) { CLAIMED.removeAll(keys.toSet()) }
	}

	/** Converts one folder after the other on up to four threads, and returns when they end. A folder with a failed file is the last one. */
	@Throws(IOException::class)
	fun run(): Summary {
		var converted = 0
		for (folder in folders) {
			val results = convert(folder)
			converted += results.count { it.step == Step.DELETED }
			val failures = results.filter { it.step == Step.FAILED }
			if (!failures.isEmpty()) LOG.error(Alert.text(folder, results.count { it.step == Step.DELETED }, failures, to, from))
			if (cancelled || !failures.isEmpty()) return Summary(converted, failures, cancelled)
		}
		return Summary(converted, emptyList(), false)
	}

	private fun convert(folder: Path): List<FileResult> {
		if (!Files.isDirectory(folder)) return emptyList()
		Regions.prepare(folder)
		val staging = folder.toRealPath().let { it.resolveSibling("new_${it.fileName}") } // on the same disk, so that a rename is atomic
		clean(staging)
		val candidates = FolderScan.list(folder, from, to)
		if (candidates.isEmpty()) return emptyList()
		Files.createDirectories(staging)
		val results = Collections.synchronizedList(ArrayList<FileResult>())
		val next = AtomicInteger()
		val workers = List(minOf(threads, candidates.size)) { number ->
			Thread({
				while (true) {
					val candidate = candidates.getOrNull(next.getAndIncrement()) ?: break
					if (cancelled || !proceed()) break
					results.add(convert(folder, staging, candidate).also(::report))
				}
			}, "linear-convert-${number + 1}").apply { isDaemon = true; start() }
		}
		join(workers)
		clean(staging)
		return results.sortedBy { it.source }
	}

	// An interrupt only stops the conversion between two files: passed on to a worker, it would close the channel in use.
	private fun join(workers: List<Thread>) {
		var interrupted = false
		for (worker in workers) while (true) try {
			worker.join()
			break
		} catch (_: InterruptedException) {
			interrupted = true
			cancelled = true
		}
		if (interrupted) Thread.currentThread().interrupt()
	}

	// What a killed run left there. Its sources are still in the folder.
	private fun clean(staging: Path) {
		if (Files.isDirectory(staging)) try {
			Files.newDirectoryStream(staging).use { files -> files.filter(Files::isRegularFile).forEach(Files::delete) }
			Files.delete(staging)
		} catch (e: IOException) {
			LOG.warn("Linear conversion: cannot remove {}, which nothing uses", staging, e)
		}
	}

	private fun proceed(): Boolean {
		val go = try {
			listener.proceed()
		} catch (e: Exception) {
			LOG.warn("Linear conversion: the listener failed, so the conversion ends", e)
			false
		}
		if (!go) cancelled = true
		return go
	}

	private fun report(result: FileResult) = try {
		listener.onFile(result)
	} catch (e: Exception) {
		LOG.warn("Linear conversion: listener onFile threw for {}", result.source, e)
	}

	private fun convert(folder: Path, staging: Path, candidate: Candidate): FileResult {
		fun result(step: Step, detail: String) = FileResult(candidate.source, candidate.target, step, detail)
		if (candidate.skip != null) return result(Step.SKIPPED, candidate.skip)
		for (attempt in 1..ATTEMPTS) try {
			return result(Step.DELETED, attempt(folder, staging, candidate, attempt))
		} catch (e: Deferred) {
			LOG.info("Linear conversion: {} was left for later: {}", candidate.source, e.message)
			return result(Step.SKIPPED, "attempt $attempt deferred before delete: ${e.message}")
		} catch (e: Conflict) {
			return result(Step.FAILED, "${e.message}")
		} catch (e: Throwable) {
			val reason = "${e.javaClass.simpleName}: ${e.message}"
			if (attempt == ATTEMPTS) return result(Step.FAILED, "$ATTEMPTS attempts exhausted (FAILED); last error: $reason")
			try {
				listener.onRetry(candidate.source, attempt, reason)
			} catch (other: Exception) {
				LOG.warn("Linear conversion: listener onRetry threw for {}", candidate.source, other)
			}
		}
		error("unreachable")
	}

	private fun attempt(folder: Path, staging: Path, candidate: Candidate, attempt: Int): String {
		val target = candidate.target
		check(folder, FolderScan.files(target), emptyMap()) // before the work of reading them
		val files = FolderScan.files(target).filter(PairCheck::isUsable)
		if (files.isEmpty()) throw Deferred("nothing to convert, its files had no data")
		val verdict = PairCheck.judge(files, target)
		val contents = verdict.contents
		if (verdict.keep != target || candidate.rewrite) {
			val staged = staging.resolve(target.fileName)
			try {
				write(staged, verdict.content)
				report(FileResult(candidate.source, target, Step.CONVERTED, "attempt $attempt conversion ok"))
				val copy = Content.read(staged)
				if (copy.count != verdict.content.count || !verdict.content.isIn(copy) || !copy.hasTimes(verdict.content)) throw IOException("$staged differs from what was written to it")
				report(FileResult(candidate.source, target, Step.VALIDATED, "attempt $attempt validation ok: chunks=${copy.count} size=${Files.size(staged)}B, chunks and times are equal"))
				check(folder, files, contents)
				for (file in verdict.unreadable) LOG.warn("{} cannot be read and was moved to {}", file, SafeFiles.setAside(file))
				for (file in setOf(verdict.keep, target)) preserve(file, contents[file])
				// They go first, because the .mca needs them. When it does not follow, nothing uses them.
				for (file in SafeFiles.externals(staged)) {
					SafeFiles.force(file)
					SafeFiles.move(file, folder.resolve(file.fileName))
				}
				Regions.swap(staged, verdict.keep) { check(folder, setOf(verdict.keep, target), mapOf(verdict.keep to verdict.content)) }
			} finally {
				// Without listOf, + adds each name of the path instead of the path.
				for (file in SafeFiles.externals(staged) + listOf(staged)) Files.deleteIfExists(file)
			}
		}
		for ((file, content) in contents) if (file != verdict.keep && file != target) {
			preserve(file, content)
			Regions.discard(file) { check(folder, setOf(file), mapOf(file to content)) }
		}
		return "converted+validated+deleted on attempt $attempt"
	}

	// The file has something that no other file will have.
	private fun preserve(file: Path, content: Content?) {
		content?.aside?.let { SafeFiles.preserve(file, it) }
	}

	// Leaves the region for a later run when the server uses its files.
	private fun check(folder: Path, files: Collection<Path>, contents: Map<Path, Content>) {
		if (FolderFlush.isDirty(folder)) throw Deferred("loaded or recently written during conversion, re-run to finish")
		if (files.any(Regions::isHosted)) throw Deferred("kept: opened by the server since startup; restart and re-run the convert before the region loads")
		if (contents.any { (file, content) -> SafeFiles.stamp(file) != content.stamp }) throw Deferred("source changed during conversion, re-run to finish")
	}

	private class Deferred(reason: String) : IOException(reason)

	private fun write(path: Path, content: Content) = if (to == Format.ANVIL) writeAnvil(path, content) else writeLinear(path, content)

	private fun writeLinear(path: Path, content: Content) {
		val frames = arrayOfNulls<ByteArray>(LinearRegion.GRID * LinearRegion.GRID)
		val hashes = LongArray(frames.size)
		for (b in frames.indices) {
			val bucket = Bucket(1024 / frames.size)
			for (slot in bucket.times.indices) {
				val index = BucketLayout.V3.index(LinearRegion.GRID, b, slot)
				bucket.chunks[slot] = content.chunks[index]
				bucket.times[slot] = content.times[index]
			}
			frames[b] = BucketCodec.encode(bucket, level)?.also { hashes[b] = BucketCodec.hash(it) }
		}
		SafeFiles.replace(path) { BucketLayout.write(it, LinearRegion.GRID, frames, hashes) }
	}

	private fun writeAnvil(path: Path, content: Content) {
		val times = ByteBuffer.allocate(ANVIL_HEADER - ANVIL_TIMES)
		Regions.anvil.open(path, path.parent).use { store ->
			for (i in content.chunks.indices) {
				val chunk = content.chunks[i] ?: continue
				store.write(ChunkKey.of(path, i), ByteBuffer.wrap(Envelope.plain(chunk)))
				times.putInt(i * 4, content.times[i])
			}
			store.flush()
		}
		// The code of the server stored the time of the conversion.
		FileChannel.open(path, WRITE).use { while (times.hasRemaining()) it.write(times, ANVIL_TIMES.toLong() + times.position()) }
	}

	private companion object {
		const val ATTEMPTS = 3
		val LOG = LoggerFactory.getLogger("LinearMC")
		val CLAIMED = HashSet<Path>()
	}
}
