package io.linearmc.server

import io.linearmc.flush.FlushListener
import io.linearmc.horizon.event.LinearRegionFlushCompletedEvent
import io.papermc.paper.event.linear.LinearRegionFlushCompletedEvent as PaperFlushEvent
import io.papermc.paper.linear.LinearStats
import net.minecraft.util.Util
import org.bukkit.Bukkit
import org.bukkit.event.Event
import org.bukkit.event.world.LinearRegionFlushCompletedEvent as BukkitFlushEvent

/** What the flush events have in common. They are called on a thread of their own after a batch of saves, so a listener must not touch a world. */
abstract class FlushEvent internal constructor(val elapsedMicros: Long, val totals: LinearStats.FolderSnapshot) : Event(true) {
	val worldName: String get() = totals.worldName

	/** `region`, `entities` or `poi`. */
	val folderType: String get() = totals.folderType

	/** Files saved since the start. */
	val filesFlushed: Long get() = totals.filesFlushed

	/** Saves that failed since the start. */
	val failures: Long get() = totals.failures
}

// Tells the plugins about each batch of saves, under every name that the event has.
internal object FlushEvents : FlushListener {
	private val EVENTS = mapOf(
		LinearRegionFlushCompletedEvent.getHandlerList() to ::LinearRegionFlushCompletedEvent,
		BukkitFlushEvent.getHandlerList() to ::BukkitFlushEvent,
		PaperFlushEvent.getHandlerList() to ::PaperFlushEvent,
	)

	// Runs on the thread that saved, which can be the one of a region. Bukkit refuses the event there.
	override fun flushed(folder: String, files: Int, micros: Long) {
		val wanted = EVENTS.filterKeys { it.registeredListeners.isNotEmpty() }.values
		if (wanted.isEmpty()) return
		val totals = LinearStats.snapshot(folder).orElse(null) ?: return
		Util.nonCriticalIoPool().execute { for (event in wanted) Bukkit.getPluginManager().callEvent(event(micros, totals)) }
	}
}
