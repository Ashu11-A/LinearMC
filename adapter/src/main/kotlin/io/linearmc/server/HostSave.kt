package io.linearmc.server

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ReferenceHashTable
import ca.spottedleaf.moonrise.common.util.CoordinateUtils
import ca.spottedleaf.moonrise.common.util.TickThread
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType
import io.linearmc.flush.FolderFlush
import io.linearmc.save.CoupledSave
import io.linearmc.save.SaveHost
import io.linearmc.save.SaveLease
import java.io.IOException
import java.lang.reflect.Field
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.players.PlayerList
import org.bukkit.Bukkit
import org.bukkit.Server
import org.slf4j.LoggerFactory

/**
 * What the server calls where it saves players, so that [CoupledSave] can keep their files behind their chunks.
 * On Paper the main thread owns every chunk and player. On Folia and CanvasMC a thread owns those of the region that it ticks.
 */
object HostSave {
	private const val STOP_MILLIS = 10_000L
	private val LOG = LoggerFactory.getLogger("LinearMC")
	private var last: CoupledSave.Capture? = null // of the thread that stops the server

	private val ready = (ChunkWrites.error ?: RegionHost.error).also {
		if (it != null) LOG.error("The chunk writes or the regions of this server could not be read ({}). Coupled save stays OFF, even if coupled-save.enabled is true", it)
	} == null

	/** Whether this server has everything that a coupled save needs. If not, there are none, because a player file could get ahead of its chunks. */
	@JvmStatic
	fun resolved(): Boolean = ready

	/** Use it in place of `players.saveAll(interval)` in each tick. */
	@JvmStatic
	fun savePlayers(server: MinecraftServer, players: PlayerList, interval: Int) {
		if (isOff(server)) return
		if (!isCoupled(false)) return players.saveAll(interval)
		val region = RegionHost.current?.region()
		if (region == null && RegionHost.current != null) return // the global tick has no players
		if (CoupledSave.isDue(region) && players.getPlayers().any(TickThread::isTickThreadFor)) capture(server) { players.saveAll() }
	}

	/** Runs [save], which saves [player], when the player quits or a plugin asks for it. */
	@JvmStatic
	fun save(player: ServerPlayer, save: Runnable) {
		if (needsCapture(player)) capture(player.level().getServer(), players = save) else save.run()
	}

	/** Call it before [player] leaves the region of this thread, which can save the chunks there only now. */
	@JvmStatic
	fun leave(player: ServerPlayer) {
		attempt("save the region that a player leaves") {
			val server = player.level().getServer()
			if (needsCapture(player)) capture(server) { server.getPlayerList().saveAll() }
		}
	}

	/**
	 * Saves the region of this thread, its chunks first and its players last. With [flush] it returns when the server has written the chunks.
	 * The files of a coupled save follow later. Returns false when the chunks could not be saved.
	 */
	@JvmStatic
	fun saveRegion(server: MinecraftServer, flush: Boolean): Boolean = saveRegion(server, flush, isCoupled(false))

	internal fun saveRegion(server: MinecraftServer, flush: Boolean, coupled: Boolean): Boolean {
		if (coupled) return capture(server, flush) { server.getPlayerList().saveAll() }
		saveChunks(server, flush)
		server.getPlayerList().saveAll()
		return true
	}

	/** Call it at the end of `setAutoSave`, where [changed] is the result. */
	@JvmStatic
	fun autoSaveChanged(server: MinecraftServer, enabled: Boolean, changed: Boolean) {
		val limit = SaveLease.limit
		SaveLease.change(enabled, changed) {
			val task = Runnable {
				if (!server.setAutoSave(true)) return@Runnable
				val message = SaveLease.message(limit)
				LOG.warn(message)
				Bukkit.broadcast(Component.text(message, NamedTextColor.RED), Server.BROADCAST_CHANNEL_ADMINISTRATIVE)
			}
			val host = RegionHost.current
			if (host == null) server.execute(task) else host.global(task)
		}
	}

	/**
	 * Call it first when the server stops, on each thread that begins the stop. The server then saves players before the last chunks,
	 * so from now on their files stay in memory until [finishStop].
	 */
	@JvmStatic
	@Synchronized
	fun beginStop() {
		CoupledSave.beginStop()
		if (last != null || !isCoupled(false)) return
		if (RegionHost.current != null && !TickThread.isShutdownThread()) return // it only starts the thread that stops the server
		last = CoupledSave.begin(ChunkWrites(MinecraftServer.getServer()))
	}

	// Ends the capture of the stop and begins the next one, so that a save in the middle of the stop does not wait for finishStop.
	@Synchronized
	internal fun handOver() {
		val capture = last ?: return
		if (!CoupledSave.isCapturing()) return // the capture belongs to another thread
		capture.close()
		last = CoupledSave.begin(ChunkWrites(MinecraftServer.getServer()))
	}

	/** Call it after the last chunk write, on the thread that stops the server. Then every region and player file is on disk. */
	@JvmStatic
	@Synchronized
	fun finishStop() {
		val good = attempt("save every region") {
			FolderFlush.evictAll()
			check(FolderFlush.snapshots().values.all { it.dirty == 0 }) { "Some regions have changes that are not on disk" }
		} and
			attempt("save the players") { last?.close() } and
			attempt("save the players") { CoupledSave.finishStop(STOP_MILLIS) } and
			attempt("end the flush threads") { FolderFlush.shutdown() }
		if (good) LOG.info("LinearMC: final stop drain complete") else LOG.error("LinearMC: final stop drain failed")
	}

	// Whether player files go through a capture now. A barrier needs that even if the option is off.
	internal fun isCoupled(barrier: Boolean) = ready && (barrier || CoupledSave.isEnabled())

	internal fun writes(server: MinecraftServer): SaveHost? = if (ChunkWrites.error == null) ChunkWrites(server) else null

	// During the stop too: a region may still tick when it begins.
	private fun needsCapture(player: ServerPlayer) =
		isCoupled(false) && !CoupledSave.isCapturing() && TickThread.isTickThreadFor(player) && !isOff(player.level().getServer())

	// Whether save-off holds here. On Paper a capture has all worlds, so one of them is enough.
	private fun isOff(server: MinecraftServer) = RegionHost.current?.level()?.noSave ?: server.getAllLevels().any { it.noSave }

	// Returns false when the chunks could not be saved. The players are saved anyway, because one may be about to quit.
	private fun capture(server: MinecraftServer, flush: Boolean = false, players: Runnable): Boolean = CoupledSave.begin(ChunkWrites(server)).use {
		val saved = attempt("save the chunks of a region") { saveChunks(server, flush) }
		players.run()
		saved
	}

	private fun saveChunks(server: MinecraftServer, flush: Boolean) {
		val host = RegionHost.current
		if (host != null) return host.saveChunks(host.level()!!, flush)
		for (level in server.getAllLevels()) level.`moonrise$getChunkTaskScheduler`().chunkHolderManager.saveAllChunks(flush, false, false, false)
	}

	private inline fun attempt(what: String, action: () -> Unit): Boolean = try {
		action()
		true
	} catch (e: Throwable) {
		LOG.error("Could not {}", what, e)
		false
	}
}

// The chunk writes of the worlds that the server has now. Other threads must not ask the server for its worlds.
private class ChunkWrites(server: MinecraftServer) : SaveHost {
	private val levels = server.getAllLevels().toList()

	// All worlds, because a player may have been in another one a moment ago.
	override fun listInFlight(out: MutableList<Any>) {
		for (level in levels) for (type in RegionFileType.entries) table(MoonriseRegionFileIO.getControllerFor(level, type)).valueIterator().forEachRemaining(out::add)
	}

	override fun stateOf(task: Any): Int {
		val waiting = table(controller[task])[CoordinateUtils.getChunkKey(x.getInt(task), z.getInt(task))] === task
		if (failed.getBoolean(task)) return SaveHost.FAILED // it is set before the task leaves the table, so it has to be read after that
		return if (waiting) SaveHost.PENDING else SaveHost.DONE
	}

	// The storage of a closed world fails here, but closing it has forced its files.
	@Throws(IOException::class)
	override fun flushStorages() {
		for (level in levels) if (!level.`moonrise$getChunkTaskScheduler`().hasShutdown()) MoonriseRegionFileIO.flushRegionStorages(level)
	}

	// The server keeps its tasks private.
	companion object {
		private lateinit var tasks: Field
		private lateinit var controller: Field
		private lateinit var x: Field
		private lateinit var z: Field
		private lateinit var failed: Field
		val error: String? = try {
			val task = Class.forName("${MoonriseRegionFileIO::class.java.name}\$ChunkIOTask", false, MoonriseRegionFileIO::class.java.classLoader)
			tasks = open(RegionDataController::class.java, "chunkTasks")
			check(tasks.type == ConcurrentChainedLong2ReferenceHashTable::class.java) { "$tasks" }
			controller = open(task, "regionDataController")
			x = open(task, "chunkX")
			z = open(task, "chunkZ")
			failed = open(task, "failedWrite")
			null
		} catch (e: Exception) {
			"$e"
		}

		private fun open(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }

		private fun table(controller: Any) = tasks[controller] as ConcurrentChainedLong2ReferenceHashTable<*>
	}
}
