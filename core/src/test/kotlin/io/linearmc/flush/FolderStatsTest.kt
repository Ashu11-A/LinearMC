package io.linearmc.flush

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// The window of the p50 and p99. A window ends after 1024 saves; the end after five minutes has no test.
class FolderStatsTest {
	private val stats = FolderStats()

	private fun save(count: Int, micros: Long) = repeat(count) { stats.saved(micros, 10, 4) }

	private fun times() = stats.snapshot(0).run { p50Micros to p99Micros }

	@Test
	fun nothingSavedYet() = stats.snapshot(3).run {
		assertEquals(listOf(3L, 0L, 0L, 0L, -1L), listOf(dirty.toLong(), files, p50Micros, p99Micros, idleMillis))
	}

	@Test
	fun timeIsRoundedUpToItsStep() {
		val steps = mapOf(
			0L to 1_000L, 1_000L to 1_000L, 1_001L to 5_000L, 90_000L to 100_000L, 500_000L to 500_000L, 1_000_000L to 1_000_000L,
			1_500_000L to 2_000_000L, 3_000_000L to 5_000_000L, 5_000_000L to 5_000_000L, 5_000_001L to 5_000_001L, 8_000_000L to 5_000_001L,
		)
		for ((micros, step) in steps) FolderStats().let {
			it.saved(micros, 0, 0)
			assertEquals(step, it.snapshot(0).p99Micros, "$micros us")
		}
	}

	@Test
	fun oneSlowSaveInAHundredIsLeftOut() {
		save(99, 2_000)
		save(1, 8_000_000)
		assertEquals(5_000L to 5_000L, times())
		save(1, 8_000_000)
		assertEquals(5_000L to 5_000_001L, times())
	}

	@Test
	fun previousWindowAnswersUntilTheNewOneHasEnough() {
		save(1024, 8_000_000)
		save(9, 2_000)
		assertEquals(5_000_001L to 5_000_001L, times())
		save(1, 2_000)
		assertEquals(5_000L to 5_000L, times(), "the slow window is forgotten")
	}

	@Test
	fun oldWindowNeverComesBack() {
		save(1024, 8_000_000)
		save(1024, 2_000)
		save(1, 20_000)
		assertEquals(5_000L to 5_000L, times())
		assertEquals(listOf(2049L, 20490L, 8196L), stats.snapshot(0).run { listOf(files, rawBytes, storedBytes) }, "the totals keep every save")
	}

	@Test
	fun failuresAreNotInTheWindow() {
		save(20, 2_000)
		repeat(50) { stats.failed() }
		assertEquals(5_000L to 5_000L, times())
		assertEquals(listOf(20L, 50L), stats.snapshot(0).run { listOf(files, failures) })
	}
}
