package io.linearmc.horizon.event

import io.linearmc.server.FlushEvent
import io.papermc.paper.linear.LinearStats
import org.bukkit.event.HandlerList

/** A batch of regions was saved. This is the name that the event always had on Horizon. */
class LinearRegionFlushCompletedEvent internal constructor(elapsedMicros: Long, totals: LinearStats.FolderSnapshot) : FlushEvent(elapsedMicros, totals) {
	override fun getHandlers(): HandlerList = HANDLERS

	companion object {
		private val HANDLERS = HandlerList()

		@JvmStatic
		fun getHandlerList(): HandlerList = HANDLERS
	}
}
