package io.linearmc.command

import io.linearmc.config.Format
import io.linearmc.convert.ConvertListener
import io.linearmc.convert.FileResult
import io.linearmc.convert.Step
import io.linearmc.convert.Summary
import java.nio.file.Path
import java.util.UUID
import org.slf4j.LoggerFactory

internal enum class JobState(val text: String) {
	QUEUED("Waiting"),
	RUNNING("Working"),
	PAUSED("Paused"),
	DONE("Finished"),
	FAILED("Stopped"),
	CANCELLED("Cancelled");

	val isFinal get() = this >= DONE
}

// The conversion of one world and how far it got.
internal class ConvertJob(val request: Action.Convert, val folders: List<Path>, val level: Int) : ConvertListener {
	val id = "${UUID.randomUUID()}"
	val name = id.take(8)
	val created = System.nanoTime()

	@Volatile
	var state = JobState.QUEUED
		private set

	// How many files the conversion will look at, or 0 while that is not known.
	@Volatile var total = 0
	private var started = 0L
	private var done = 0
	private var failed = 0
	private var left = 0 // files that keep their old format
	private var attempt = 1
	private var step = ""
	private var file = ""
	private var reason: String? = null
	private var advice = ""

	private val direction = if (request.to == Format.ANVIL) "New saves back to old" else "Old saves to new faster saves"

	// Returns false when it was cancelled before.
	@Synchronized
	fun start(): Boolean {
		if (state != JobState.QUEUED) return false
		state = JobState.RUNNING
		started = System.nanoTime()
		return true
	}

	@Synchronized
	fun change(op: QueueOp) {
		check(state in op.from) { "Cannot ${op.word} convert job $id from $state" }
		state = op.next!!
	}

	// A job that was cancelled stays so.
	@Synchronized
	fun finish(summary: Summary) {
		val failure = summary.failures.firstOrNull()
		if (failure != null) fail("${failure.source}: ${failure.detail}", when {
			failure.detail.startsWith("shadow pair") -> "A copy lost its shadow. Try again."
			request.to == Format.ANVIL -> "A back-to-old file failed checks. Try again."
			else -> RETRY
		}) else if (summary.cancelled) fail("the conversion was interrupted")
		else if (!state.isFinal) state = JobState.DONE
	}

	@Synchronized
	fun fail(reason: String, advice: String = RETRY) {
		if (state.isFinal) return
		state = JobState.FAILED
		this.reason = reason
		this.advice = advice
	}

	// Holds every thread of the conversion while the job is paused.
	override fun proceed(): Boolean {
		while (state == JobState.PAUSED) Thread.sleep(100)
		return state == JobState.RUNNING
	}

	@Synchronized
	override fun onFile(result: FileResult) {
		file = "${result.source.fileName}".substringBeforeLast('.')
		when (result.step) {
			Step.CONVERTED -> step = "Copying files"
			Step.VALIDATED -> step = "Checking files"
			Step.DELETED -> { step = "Tidying old files"; done++ }
			Step.SKIPPED -> { done++; if (!result.detail.startsWith("already") && "had no data" !in result.detail) left++ }
			Step.FAILED -> failed++
		}
	}

	@Synchronized
	override fun onRetry(source: Path, attempt: Int, reason: String) {
		this.attempt = attempt + 1
		LOG.warn("[Linear] Convert {}: retry {}/3 for {} ({})", name, attempt, source, reason)
	}

	fun queuedLine(): String {
		val what = if (!request.named) direction else {
			val grid = if (request.to == Format.LINEAR) ", grid 8" else ""
			"Copy from ${from()} to ${if (request.to == Format.ANVIL) "mca" else "linear"} (level $level$grid)"
		}
		return "Queued $name for ${request.world}: $what.${if (request.dryRun) " Practice run, nothing changed." else ""}"
	}

	fun from() = request.from.name.lowercase()

	@Synchronized
	fun listLine() = fit("$name ${progress()}")

	@Synchronized
	fun statusLine() = fit("${progress()} ${if (step.isEmpty()) "" else "$step "}${remaining()}")

	// What a finished job tells the user who started it.
	@Synchronized
	fun endLines() = listOf("Convert $name ${statusLine()}") + listOfNotNull(reason?.let { "FAILED: $it" }) + detailLines()

	@Synchronized
	fun detailLines() = listOfNotNull(
		fit("$direction ${request.world}"),
		if (!step.isEmpty()) fit("$step $file") else if (state == JobState.QUEUED) "Waiting to start" else state.text,
		if (started != 0L) "Try ${minOf(attempt, 3)} of 3" else null,
		when {
			state == JobState.FAILED -> advice
			state == JobState.CANCELLED -> "Stopped by you. Start again if you want."
			request.dryRun -> "Practice run, nothing changed"
			left > 0 -> "NOT COMPLETE: $left file(s) left. Convert again later."
			state == JobState.DONE -> "Every old file was checked and replaced"
			else -> "An old file goes only after its copy is checked"
		},
	)

	private fun progress() = "${state.text} ${if (total == 0) "--" else minOf(100, (done + failed) * 100 / total)}% ${done + failed}/$total"

	private fun remaining(): String {
		val ended = done + failed
		if (state.isFinal || ended > 0 && ended >= total) return "finished"
		if (ended == 0) return "calculating"
		return "${StatsView.millis((System.nanoTime() - started) / 1_000_000 * (total - ended) / ended)} left"
	}

	private fun fit(line: String) = line.take(55) // one line of chat

	private companion object {
		const val RETRY = "Try again. Ask for help if it keeps failing."
		val LOG = LoggerFactory.getLogger("LinearMC")
	}
}
