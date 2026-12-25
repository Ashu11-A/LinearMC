package io.linearmc.save

import io.linearmc.flush.FlushPool
import io.linearmc.flush.FolderFlush
import io.linearmc.region.LinearRegion
import io.linearmc.region.SafeFiles
import io.linearmc.region.resetGlobals
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.exists
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertTrue

// A server whose chunk writes end when the test says so.
internal class TestHost(@Volatile var flush: () -> Unit = {}) : SaveHost {
	class Task(@Volatile var state: Int = SaveHost.PENDING)

	val tasks = CopyOnWriteArrayList<Task>()
	val flushes = AtomicInteger()

	override fun listInFlight(out: MutableList<Any>) {
		out.addAll(tasks)
	}

	override fun stateOf(task: Any) = (task as Task).state

	override fun flushStorages() {
		flushes.incrementAndGet()
		flush()
	}

	fun task() = Task().also(tasks::add)
}

internal fun freshStart() {
	LinearRegion.marker = LinearRegion.TRACK
	FolderFlush.shutdown() // the pulse of an earlier pool would go on
	FolderFlush.pool = FlushPool()
	FolderFlush.configure(1, 3600)
	CoupledSave.reset()
	CoupledSave.backoff = 5
	PlayerFiles.configure(true)
	SaveBarrier.last = 0
}

internal fun freshEnd() {
	SafeFiles.step = {}
	CoupledSave.reset()
	FolderFlush.evictAll()
	FolderFlush.shutdown()
	resetGlobals()
}

internal fun until(what: String, condition: () -> Boolean) {
	val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
	while (!condition()) {
		assertTrue(System.nanoTime() < end, "still waiting: $what")
		Thread.sleep(2)
	}
}

internal fun text(path: Path): String? = if (path.exists()) path.readText() else null
