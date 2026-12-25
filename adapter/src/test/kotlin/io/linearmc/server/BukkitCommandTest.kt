package io.linearmc.server

import io.papermc.paper.command.brigadier.CommandSourceStack
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.Logger
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.Property
import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.BlockCommandSender
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class BukkitCommandTest {
	@TempDir
	lateinit var world: Path

	private val linear = BukkitCommand.linear()
	private val stats = BukkitCommand.stats()
	private val id = UUID.randomUUID()
	private val log = CopyOnWriteArrayList<String>()
	private val logger = LogManager.getLogger("LinearMC") as Logger
	private val appender = object : AbstractAppender("test", null, null, false, Property.EMPTY_ARRAY) {
		override fun append(event: LogEvent) {
			log.add(event.message.formattedMessage)
		}
	}
	private val server = Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }
	private var online: Player? = null

	private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
		Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
			answer(method.name, args ?: emptyArray()) ?: if (method.returnType == Boolean::class.java) false else null
		} as T

	// Like a command block, it refuses messages from another thread.
	private inline fun <reified T : CommandSender> sender(lines: MutableList<String>, vararg nodes: String, anyThread: Boolean = false): T {
		val thread = Thread.currentThread()
		return fake { name, args ->
			when (name) {
				"hasPermission" -> args[0] in nodes || nodes.isEmpty()
				"getUniqueId" -> id
				"sendMessage" -> null.also {
					check(anyThread || Thread.currentThread() === thread) { "wrong thread" }
					lines.add(args[0] as String)
				}
				else -> null
			}
		}
	}

	@BeforeEach
	fun start() {
		val worlds = listOf("world_nether", "world").map { name ->
			fake<World> { method, _ -> when (method) { "getName" -> name; "getWorldFolder" -> world.toFile(); else -> null } }
		}
		server.set(null, fake<Server> { method, args ->
			when (method) {
				"getWorlds" -> worlds
				"getWorld" -> worlds.find { it.name == args[0] }
				"getPlayer" -> online?.takeIf { args[0] == id }
				else -> null
			}
		})
		appender.start()
		logger.addAppender(appender)
	}

	@AfterEach
	fun stop() {
		logger.removeAppender(appender)
		server.set(null, null)
	}

	// Lists what a conversion of the world would take, and returns after its thread ended.
	private fun plan(sender: CommandSender) {
		for (name in listOf("region/r.0.0.mca", "entities/r.1.0.mca", "data/r.2.0.mca")) world.resolve(name).let { Files.createDirectories(it.parent); Files.write(it, byteArrayOf(1)) }
		val before = Thread.getAllStackTraces().keys
		linear.execute(sender, "linear", arrayOf("convert", "world"))
		(Thread.getAllStackTraces().keys - before).filter { it.name.startsWith("linear-convert-") }.forEach { it.join() }
	}

	@Test
	fun eachPartNeedsItsPermission() {
		val lines = ArrayList<String>()
		for (node in listOf("linear", "linearstats", "convert", "queue")) assertTrue(linear.canUse(sender(lines, "linear.command.$node")), node)
		val nobody = sender<CommandSender>(lines, "other")
		assertFalse(linear.canUse(nobody) || linear.testPermissionSilent(nobody) || stats.canUse(nobody) || stats.testPermissionSilent(nobody))
		assertFalse(stats.canUse(sender(lines, "linear.command.linear")))
		assertTrue(stats.testPermissionSilent(sender(lines, "linear.command.linearstats")))
		assertEquals(null to "linear.command.linearstats", linear.permission() to stats.permission())
		assertTrue(lines.isEmpty())
		linear.execute(sender(lines, "linear.command.queue"), "linear", arrayOf("convert", "world"))
		stats.execute(sender(lines, "linear.command.linear"), "linearstats", emptyArray())
		assertEquals(listOf("linear convert", "linearstats").map { "You do not have permission to use $it." }, lines)
	}

	@Test
	fun bothWaysToCallShareTheJobs() {
		val lines = ArrayList<String>()
		val console = sender<ConsoleCommandSender>(lines)
		val stack = fake<CommandSourceStack> { name, _ -> if (name == "getSender") console else null }
		plan(console)
		val job = lines.single().split(' ')[1]
		BukkitCommand.linear().execute(stack, arrayOf("queue", "list"))
		assertTrue(lines.drop(1).any { it.startsWith(job) }, "$lines")
		assertEquals(1, linear.suggest(stack, arrayOf("queue", "status", job)).size)
		stats.execute(stack, emptyArray())
		assertTrue(lines.last().startsWith("§"), lines.last())
		assertEquals(listOf("world", "world_nether"), stats.suggest(stack, emptyArray()))
		assertEquals(listOf("world_nether"), stats.tabComplete(console, "linearstats", arrayOf("world_")))
		assertEquals(emptyList<String>(), stats.suggest(stack, arrayOf("world", "")))
		assertTrue("stats" in linear.suggest(stack, emptyArray()))
	}

	@Test
	fun lateAnswerOfACommandBlockIsInTheLog() {
		val lines = CopyOnWriteArrayList<String>()
		plan(sender<BlockCommandSender>(lines))
		assertTrue(lines.single().startsWith("Queued "), "$lines")
		val found = listOf("Dry-run plan for 'world': 2 candidate file(s) toward .linear (region=1, entities=1);", "region/r.0.0.mca", "entities/r.1.0.mca")
		for (text in found) assertTrue(log.any { text in it && "could not be sent" !in it }, "$text: $log")
	}

	@Test
	fun lateAnswerFollowsThePlayer() {
		val (old, new) = List(2) { CopyOnWriteArrayList<String>() }
		online = sender<Player>(new, anyThread = true)
		plan(sender<Player>(old))
		assertTrue(old.single().startsWith("Queued ") && new.first().startsWith("Dry-run plan"), "$old $new")
		online = null
		log.clear()
		plan(sender<Player>(old))
		assertEquals(2, old.size)
		assertTrue(log.any { "Dry-run plan" in it }, "$log")
	}
}
