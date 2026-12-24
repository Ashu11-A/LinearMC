package io.linearmc.flush

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.LongAdder
import kotlin.math.ceil

/** Counts what happens in one storage folder, for the commands that show it. */
class FolderStats internal constructor() {
	private val hits = LongAdder()
	private val misses = LongAdder()
	private val rejects = LongAdder()

	// The rest changes only when a file is saved or refused, so one monitor is enough.
	private var files = 0L
	private var failures = 0L
	private var quarantines = 0L
	private var conflicts = 0L
	private var rawBytes = 0L
	private var storedBytes = 0L
	private var saved = 0L // when the last save ended

	// How many saves took up to each of STEPS. The previous window answers until the new one has enough of them.
	private var recent = IntArray(STEPS.size)
	private var previous = IntArray(STEPS.size)
	private var began = System.nanoTime()

	/** The region was open already. */
	fun hit() = hits.increment()

	/** The region had to be opened. */
	fun miss() = misses.increment()

	/** A chunk was over the size limit. */
	fun reject() = rejects.increment()

	@Synchronized
	internal fun saved(micros: Long, raw: Long, stored: Long) {
		files++
		rawBytes += raw
		storedBytes += stored
		saved = System.nanoTime()
		if (recent.sum() >= SAMPLES || saved - began >= WINDOW) {
			previous = recent
			recent = IntArray(STEPS.size)
			began = saved
		}
		recent[STEPS.indexOfFirst { micros <= it }.let { if (it < 0) STEPS.lastIndex else it }]++
	}

	@Synchronized
	internal fun failed() {
		failures++
	}

	// An empty file was renamed.
	@Synchronized
	internal fun quarantined() {
		quarantines++
	}

	// A file that cannot be read was copied aside.
	@Synchronized
	internal fun conflict() {
		conflicts++
	}

	@Synchronized
	internal fun snapshot(dirty: Int): FolderSnapshot {
		val idle = if (files == 0L) -1 else TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - saved)
		return FolderSnapshot(dirty, files, failures, quarantines, conflicts, rawBytes, storedBytes, quantile(0.50), quantile(0.99), idle, hits.sum(), misses.sum(), rejects.sum())
	}

	private fun quantile(part: Double): Long {
		val counts = if (recent.sum() < ENOUGH && previous.sum() > 0) previous else recent
		val rank = ceil(counts.sum() * part).toInt()
		if (rank == 0) return 0
		var seen = 0
		return STEPS[counts.indices.first { seen += counts[it]; seen >= rank }]
	}

	private companion object {
		const val SAMPLES = 1024
		const val ENOUGH = 10
		val WINDOW = TimeUnit.MINUTES.toNanos(5)

		// In microseconds. The last one stands for everything over 5 s.
		val STEPS = longArrayOf(1_000, 5_000, 10_000, 25_000, 50_000, 100_000, 250_000, 500_000, 1_000_000, 2_000_000, 5_000_000, 5_000_001)
	}
}

/** The numbers of one folder at one moment. */
class FolderSnapshot internal constructor(
	/** Regions with changes to save. */
	@JvmField val dirty: Int,
	/** Region files written. */
	@JvmField val files: Long,
	@JvmField val failures: Long,
	/** Empty files that were renamed. */
	@JvmField val quarantines: Long,
	/** Files that could not be read and were copied aside. */
	@JvmField val conflicts: Long,
	/** Uncompressed size of what was written. */
	@JvmField val rawBytes: Long,
	/** Compressed size of what was written. */
	@JvmField val storedBytes: Long,
	/** Half of the last saves took at most this long. */
	@JvmField val p50Micros: Long,
	/** 99% of the last saves took at most this long. */
	@JvmField val p99Micros: Long,
	/** Time since the last save, or -1 before the first one. */
	@JvmField val idleMillis: Long,
	@JvmField val hits: Long,
	@JvmField val misses: Long,
	@JvmField val rejects: Long,
)
