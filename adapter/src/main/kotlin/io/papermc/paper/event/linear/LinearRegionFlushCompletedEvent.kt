package io.papermc.paper.event.linear

import io.linearmc.server.FlushEvent
import io.papermc.paper.linear.LinearStats
import org.bukkit.event.HandlerList

/** A batch of regions was saved. The numbers of reads and writes, and the averages, are 0: they are not measured any more. */
class LinearRegionFlushCompletedEvent internal constructor(elapsedMicros: Long, totals: LinearStats.FolderSnapshot) : FlushEvent(elapsedMicros, totals) {
	val readCount: Long get() = totals.reads
	val readMicrosAvg: Long get() = totals.readMicrosAvg
	val writeCount: Long get() = totals.writes
	val writeMicrosAvg: Long get() = totals.writeMicrosAvg
	val flushCount: Long get() = totals.flushes
	val flushMicrosAvg: Long get() = totals.flushMicrosAvg

	override fun getHandlers(): HandlerList = HANDLERS

	companion object {
		private val HANDLERS = HandlerList()

		@JvmStatic
		fun getHandlerList(): HandlerList = HANDLERS
	}
}
