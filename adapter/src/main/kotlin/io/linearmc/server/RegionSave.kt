package io.linearmc.server

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor.PrioritisedTask
import ca.spottedleaf.moonrise.common.util.CoordinateUtils
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager
import io.linearmc.flush.FolderFlush
import io.linearmc.save.CoupledSave
import io.linearmc.save.SaveBarrier
import io.linearmc.save.SaveResult
import io.linearmc.save.Ticket
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer
import net.minecraft.commands.CommandSourceStack
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.dimension.end.EnderDragonFight
import net.minecraft.world.level.storage.LevelResource
import org.slf4j.LoggerFactory

/** The `save-all` command: chunks first, then players, and with `flush` the marker of [SaveBarrier] when all of that is on disk. */
object RegionSave {
	private val LOG = LoggerFactory.getLogger("LinearMC")

	// The tick waits for it, and a watchdog kills the server after 60 s. Tests use a shorter one.
	internal var patience = 20_000L

	/** Whether the command has to call [run]. On Paper it calls [saveEverything]. */
	@JvmStatic
	fun hasRegions(): Boolean = RegionHost.current != null || RegionHost.error != null

	/** Saves every region on its own thread and tells [source] the result later. Returns at once. */
	@JvmStatic
	fun run(source: CommandSourceStack, flush: Boolean) {
		val host = RegionHost.current
		if (host == null) {
			LOG.error("save-all: the region API of this host could not be resolved ({}); nothing was saved", RegionHost.error)
			return source.sendFailure(Component.literal("LinearMC: save-all unavailable on this host (${RegionHost.error})"))
		}
		host.global {
			try {
				schedule(source, flush, host)
			} catch (e: Throwable) {
				LOG.error("save-all failed to schedule", e)
				source.sendFailure(Component.literal("LinearMC: save-all failed: $e"))
			}
		}
	}

	private fun schedule(source: CommandSourceStack, flush: Boolean, host: RegionHost) {
		val server = source.server
		if (host.saveShared(server)) source.sendSuccess({ Component.literal("Saved global data") }, true)
		val ticket = begin(server, flush, SaveBarrier.WAIT_MILLIS)
		var count = 0
		for (level in server.getAllLevels()) {
			val saved = ConcurrentHashMap.newKeySet<Long>()
			for (section in host.sections(level)) {
				count++
				ticket.queue()
				val queued = try {
					host.queue(level, section) { save(server, level, section, saved, ticket, flush, host) }
				} catch (e: Exception) {
					LOG.error("save-all: a region in world '{}' could not be scheduled", level.world.name, e)
					false
				}
				if (!queued) ticket.end(false)
			}
		}
		val text = if (count == 0) "No regions to save" else "Saving regions ($count region sections)"
		source.sendSuccess({ Component.literal(text) }, true)
		ticket.seal { result ->
			LOG.info("Saved {} regions in {}s", result.regions, "%.2f".format((result.endMillis - result.startMillis) / 1000.0))
			if (isGood(result)) source.sendSuccess({ Component.translatable("commands.save.success") }, true)
			else source.sendFailure(Component.translatable("commands.save.failed").append(Component.literal(" (${result.summary()})")))
			if (server.storageSource.checkForLowDiskSpace()) server.sendLowDiskSpaceWarning()
		}
	}

	// Runs in the region that has the section now. Regions merge and split meanwhile, so only the sections tell what is saved already.
	private fun save(server: MinecraftServer, level: ServerLevel, section: Long, saved: MutableSet<Long>, ticket: Ticket, flush: Boolean, host: RegionHost) {
		var done = false
		try {
			if (section !in saved) {
				val region = host.region()!!
				ticket.claim(region)
				saved.addAll(host.sections(region))
				val coupled = HostSave.isCoupled(flush)
				done = HostSave.saveRegion(server, flush && !coupled, coupled) // the ticket waits for a capture, so this thread does not
			} else done = true
		} catch (e: Throwable) {
			LOG.error("save-all: region save failed in world '{}'", level.world.name, e)
		} finally {
			ticket.end(done)
		}
	}

	/** Use it in place of the method of the same name in [MinecraftServer]. With [flush] this thread waits, as it always did on Paper. */
	@JvmStatic
	fun saveEverything(server: MinecraftServer, silent: Boolean, flush: Boolean, force: Boolean): Boolean {
		if (!flush) return hold(server, false) { server.saveEverything(silent, false, force) }
		val ticket = begin(server, true, patience)
		ticket.claim(null)
		val result = CompletableFuture<SaveResult>()
		var saved = false
		try {
			saved = hold(server, true) { server.saveEverything(silent, true, force) }
		} finally { // also after an exception, so that the marker tells about it
			if (!saved) ticket.fail()
			HostSave.handOver() // the ticket waits for the player files
			ticket.seal(result::complete)
			result.join()
		}
		return saved && isGood(result.join())
	}

	// The server saves the players first, so their files are held back until the chunks are on disk.
	private inline fun hold(server: MinecraftServer, flush: Boolean, save: () -> Boolean): Boolean {
		if (HostSave.isCoupled(flush)) return CoupledSave.begin(HostSave.writes(server)!!).use { save() }
		val saved = save()
		if (flush) { // without captures, save them again
			FolderFlush.flushAll(true)
			server.getPlayerList().saveAll()
		}
		return saved
	}

	private fun begin(server: MinecraftServer, flush: Boolean, millis: Long) =
		SaveBarrier.begin(server.getWorldPath(LevelResource.ROOT), flush, HostSave.writes(server), millis)

	private fun Ticket.end(good: Boolean) {
		if (!good) fail()
		done()
	}

	private fun isGood(result: SaveResult) = result.failed == 0 && (result.marked || !result.flush)
}

// The regions of Folia and CanvasMC. Paper has no such classes, so nothing here can be compiled against them.
internal interface RegionHost {
	// The region that this thread ticks, and its world.
	fun region(): Any?
	fun level(): ServerLevel?

	// The land of a region, or of every region of a world, as keys of squares of chunks.
	fun sections(region: Any): Collection<Long>
	fun sections(level: ServerLevel): Collection<Long>

	// Runs the task in the region that has the section by then. Returns false when it will not run.
	fun queue(level: ServerLevel, section: Long, task: Runnable): Boolean

	// Runs the task on the thread that belongs to no region.
	fun global(task: Runnable)

	// Saves the chunks of the region that this thread ticks.
	fun saveChunks(level: ServerLevel, flush: Boolean)

	// Saves what belongs to no region, on the global thread. Returns false on a server that does it only when it stops.
	fun saveShared(server: MinecraftServer): Boolean

	companion object {
		// Why the regions of this server cannot be used, or null.
		var error: String? = null
			private set

		// Null on Paper. Tests set their own.
		@Volatile var current: RegionHost? = try {
			Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler", false, MinecraftServer::class.java.classLoader)
		} catch (_: ClassNotFoundException) {
			null
		}?.let(::find)

		private fun find(scheduler: Class<*>) = try {
			FoundRegions(scheduler)
		} catch (e: Throwable) {
			error = "$e"
			null
		}
	}
}

private class FoundRegions(scheduler: Class<*>) : RegionHost {
	// Handles, because every tick calls these two, and reflection would allocate.
	private val region = handle(scheduler.getMethod("getCurrentRegion"))
	private val data = handle(scheduler.getMethod("getCurrentRegionizedWorldData"))
	private val world = scheduler.getMethod("getCurrentRegionizedWorldData").returnType.getField("world")
	private val server = scheduler.sibling("RegionizedServer")
	private val instance = server.getMethod("getInstance")
	private val addTask = server.getMethod("addTask", Runnable::class.java)
	private val queue = server.getField("taskQueue")
	private val create = queue.type.getMethod("createTickTaskQueue", ServerLevel::class.java, INT, INT, Runnable::class.java)
	private val regions = ServerLevel::class.java.getField("regioniser")
	private val forEach = regions.type.getMethod("computeForAllRegions", Consumer::class.java)
	private val shift = regions.type.getField("sectionChunkShift")
	private val owned = scheduler.sibling("ThreadedRegionizer\$ThreadedRegion").getMethod("getOwnedSections")
	private val saveChunks = ChunkHolderManager::class.java.getMethod("saveAllChunksRegionised", BOOL, BOOL, BOOL, BOOL, BOOL, BOOL, BOOL)

	// Only in CanvasMC.
	private val saveGlobal = optional { server.getMethod("autosaveSafeGlobalData", BOOL, BOOL) }
	private val saveWorld = optional { server.getMethod("autosaveSafeWorldData", BOOL, BOOL, ServerLevel::class.java) }
	private val saveDragon = optional { EnderDragonFight::class.java.getField("forceSaveAttemptOnNextTick") }
	private val lastSave = optional { ServerLevel::class.java.getField("lastWorldAutoSave") }
	private val firstSave = optional { ServerLevel::class.java.getMethod("createInitialAutosavePoint") }

	override fun region(): Any? = region.invokeExact()

	override fun level(): ServerLevel? = data.invokeExact()?.let { world[it] as ServerLevel }

	@Suppress("UNCHECKED_CAST")
	override fun sections(region: Any) = owned.invoke(region) as Collection<Long>

	override fun sections(level: ServerLevel): Collection<Long> {
		val all = ArrayList<Any>()
		forEach.invoke(regions[level], Consumer(all::add))
		return all.flatMap(::sections)
	}

	override fun queue(level: ServerLevel, section: Long, task: Runnable): Boolean {
		val shift = shift.getInt(regions[level])
		val queued = create.invoke(queue[instance.invoke(null)], level, CoordinateUtils.getChunkX(section) shl shift, CoordinateUtils.getChunkZ(section) shl shift, task)
		return (queued as PrioritisedTask).queue()
	}

	override fun global(task: Runnable) {
		addTask.invoke(instance.invoke(null), task)
	}

	// The last true is for the only region of this call, so that flush waits.
	override fun saveChunks(level: ServerLevel, flush: Boolean) {
		saveChunks.invoke(level.`moonrise$getChunkTaskScheduler`().chunkHolderManager, flush, false, false, false, false, true, false)
	}

	// The same steps as the save-all of CanvasMC.
	override fun saveShared(server: MinecraftServer): Boolean {
		if (saveGlobal == null || saveWorld == null) return false
		val regionized = instance.invoke(null)
		saveGlobal.invoke(regionized, true, true)
		for (level in server.getAllLevels()) {
			saveWorld.invoke(regionized, true, true, level)
			level.getDragonFight()?.let { saveDragon?.setBoolean(it, true) }
			if (firstSave != null) lastSave?.set(level, firstSave.invoke(null))
		}
		return true
	}

	private companion object {
		val INT: Class<*> = Int::class.javaPrimitiveType!!
		val BOOL: Class<*> = Boolean::class.javaPrimitiveType!!

		fun handle(method: Method): MethodHandle = MethodHandles.publicLookup().unreflect(method).asType(MethodType.methodType(Any::class.java))

		fun Class<*>.sibling(name: String): Class<*> = Class.forName("$packageName.$name", false, classLoader)

		fun <T> optional(member: () -> T): T? = try {
			member()
		} catch (_: ReflectiveOperationException) {
			null
		}
	}
}
