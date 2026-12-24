package io.linearmc.save

import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory

/** Ends a `save-off` that nobody turned back on, for example because the backup program died. Otherwise the server would never save again. */
object SaveLease {
	private const val DEFAULT = 120L
	private val LOG = LoggerFactory.getLogger("LinearMC")
	private var turn = 0 // counts the changes, so an older lease knows that it is over
	internal var unit = TimeUnit.SECONDS // tests use a shorter one

	/** How long saving may stay off, in seconds. With 0 there is no limit. */
	@JvmStatic
	@Volatile
	var limit = DEFAULT
		private set

	/** The value of `save-off-max-duration`, for the next `save-off`. */
	@JvmStatic
	fun configure(seconds: Long) {
		limit = if (seconds < 0) DEFAULT else seconds
	}

	/**
	 * Call it after saving was turned on or off for the whole server. [changed] is false when it already was in that state.
	 * [release] runs on a thread of its own when the time is over, and has to turn saving on.
	 */
	@JvmStatic
	@Synchronized
	fun change(enabled: Boolean, changed: Boolean, release: Runnable) {
		if (!changed) return
		val lease = ++turn
		val time = limit
		if (enabled || time == 0L) return
		Thread.ofVirtual().name("linear-save-lease").start {
			unit.sleep(time)
			if (!end(lease)) return@start
			try {
				release.run()
			} catch (e: Throwable) {
				LOG.error("save-off lease: could not re-enable saving", e)
			}
		}
	}

	@Synchronized
	private fun end(lease: Int): Boolean = (lease == turn).also { if (it) turn++ }

	/** What to tell the console and the operators when saving was off for [seconds] and is on again. */
	@JvmStatic
	fun message(seconds: Long): String =
		"Saving was off for $seconds s, longer than linear.save-off-max-duration ($limit s): saving re-enabled automatically. Run save-off again if you still need it."
}
