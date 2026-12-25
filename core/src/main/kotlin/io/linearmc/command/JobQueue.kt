package io.linearmc.command

import io.linearmc.config.Config
import io.linearmc.config.Format
import io.linearmc.convert.Converter
import io.linearmc.convert.FolderScan
import io.linearmc.convert.Summary
import io.linearmc.flush.FolderFlush
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

// The jobs since the server started. Each one runs on its own thread, and a folder has one conversion at a time.
internal class JobQueue {
	private val jobs = ConcurrentHashMap<String, ConvertJob>()

	// Throws when another conversion has one of the folders, and then there is no job.
	@Throws(IOException::class)
	fun submit(job: ConvertJob, user: CommandUser) {
		val request = job.request
		val converter = if (request.dryRun) null else Converter(job.folders, request.from, request.to, job.level, request.threads, job)
		jobs[job.id] = job
		tell(user, job.queuedLine())
		val run = Runnable { if (converter == null) plan(job, user) else converter.use { convert(job, it, user) } }
		Thread(run, "linear-convert-${job.name}").apply { isDaemon = true }.start()
	}

	private fun convert(job: ConvertJob, converter: Converter, user: CommandUser) {
		if (!job.start()) return
		// Regions that the server creates meanwhile must not be Linear.
		val reverse = job.request.to == Format.ANVIL
		if (reverse) job.folders.forEach { Config.force(it, Format.ANVIL) }
		try {
			for (folder in job.folders) if (FolderFlush.isDirty(folder)) FolderFlush.of(folder).flush(true)
			val dirty = job.folders.count(FolderFlush::isDirty)
			if (dirty > 0) job.fail("quiesce gate: $dirty folder(s) still dirty after flush; convert NOT started", "Files are still busy. Wait a bit, then try again.")
			else {
				job.total = job.folders.sumOf { FolderScan.list(it, job.request.from, job.request.to).size }
				job.finish(converter.run())
			}
		} catch (e: Throwable) {
			LOG.error("[Linear] Convert {} failed", job.name, e)
			job.fail("$e")
		} finally {
			if (reverse) job.folders.forEach { Config.force(it, null) }
		}
		val lines = job.endLines()
		LOG.info("[Linear] {}", (if (job.state == JobState.FAILED) lines.take(2) else listOf(lines.first(), lines.last())).joinToString(" ")) // with the reason, or whether files are left
		lines.forEach { tell(user, it) }
	}

	// Lists what a conversion would take.
	private fun plan(job: ConvertJob, user: CommandUser) {
		if (!job.start()) return
		try {
			val request = job.request
			val found = job.folders.associate { folder -> "${folder.fileName}" to FolderScan.list(folder, request.from, request.to).filter { it.skip == null } }
			val files = found.flatMap { (folder, candidates) -> candidates.map { "$folder/${it.source.fileName}" } }
			val from = if (request.named) " from ${job.from()}" else ""
			val counts = found.entries.joinToString { "${it.key}=${it.value.size}" }
			tell(user, "Dry-run plan for '${request.world}': ${files.size} candidate file(s)$from toward ${request.to.extension} ($counts); nothing converted.")
			files.take(SHOWN).forEach { tell(user, "  $it") }
			if (files.size > SHOWN) tell(user, "  ... and ${files.size - SHOWN} more.")
			job.finish(Summary(0, emptyList(), false))
		} catch (e: IOException) {
			LOG.warn("[Linear] Cannot list the files of {}", job.request.world, e)
			job.fail("$e")
			job.endLines().forEach { tell(user, it) }
		}
	}

	// The user may be gone by the time a job ends.
	private fun tell(user: CommandUser, line: String) = try {
		user.send(line)
	} catch (e: RuntimeException) {
		LOG.info("[Linear] {} (could not be sent: {})", line, e.toString())
	}

	// By age.
	fun list(): List<ConvertJob> = jobs.values.sortedWith(compareBy({ it.created }, { it.id }))

	// The jobs whose id starts with text.
	fun find(text: String): List<ConvertJob> = jobs.values.filter { it.id.startsWith(text, ignoreCase = true) }

	// Forgets the jobs that ended and returns how many.
	fun clear(): Int = jobs.values.count { it.state.isFinal && jobs.remove(it.id, it) }

	private companion object {
		const val SHOWN = 20
		val LOG = LoggerFactory.getLogger("LinearMC")
	}
}
