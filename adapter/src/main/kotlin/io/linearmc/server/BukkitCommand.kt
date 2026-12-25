package io.linearmc.server

import io.linearmc.command.CommandHost
import io.linearmc.command.CommandUser
import io.linearmc.command.HelpText
import io.linearmc.command.LinearCommand
import io.papermc.paper.command.brigadier.BasicCommand
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Path
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.slf4j.LoggerFactory

/** `/linear` or `/linearstats`, for the command map of a fork and for the lifecycle of a plugin. */
class BukkitCommand private constructor(name: String, description: String, usage: String, node: String?) :
	Command(name, description, usage, emptyList()), BasicCommand {
	private val isStats = node != null

	init {
		permission = node
	}

	override fun execute(sender: CommandSender, label: String, args: Array<String>): Boolean {
		val user = User(sender)
		if (isStats) COMMAND.stats(user, args.firstOrNull()) else COMMAND.run(user, args)
		return true
	}

	override fun execute(stack: CommandSourceStack, args: Array<String>) {
		execute(stack.sender, name, args)
	}

	override fun tabComplete(sender: CommandSender, alias: String, args: Array<String>): List<String> {
		val typed = args.ifEmpty { arrayOf("") }
		return COMMAND.complete(User(sender), if (isStats) arrayOf("stats", *typed) else typed)
	}

	override fun suggest(stack: CommandSourceStack, args: Array<String>): Collection<String> = tabComplete(stack.sender, name, args)

	override fun permission(): String? = permission

	override fun canUse(sender: CommandSender): Boolean = if (isStats) sender.hasPermission(HelpText.STATS) else COMMAND.allows(User(sender))

	override fun testPermissionSilent(target: CommandSender): Boolean = canUse(target)

	private class User(private val sender: CommandSender) : CommandUser {
		private val thread = Thread.currentThread()

		override fun can(permission: String) = sender.hasPermission(permission)

		// A conversion answers after the command ended. A command block takes no message then, and a player may have left or joined again.
		override fun send(line: String) {
			if (Thread.currentThread() === thread) return sender.sendMessage(line)
			val player = if (sender is Player) Bukkit.getPlayer(sender.uniqueId) else null
			if (player != null) player.sendMessage(line) else LOG.info("[Linear] {}", line)
		}
	}

	private object Worlds : CommandHost {
		override fun worlds(): List<String> = Bukkit.getWorlds().map { it.name }

		override fun folders(world: String): List<Path>? {
			val folder = Bukkit.getWorld(world)?.worldFolder?.toPath() ?: return null
			return listOf("region", "entities", "poi").map(folder::resolve)
		}
	}

	companion object {
		private val LOG = LoggerFactory.getLogger("LinearMC")
		private val COMMAND = LinearCommand(Worlds) // it has the conversion jobs, so there is only one

		/** `/linear`. Each part of it checks its own permission. */
		@JvmStatic
		fun linear() = BukkitCommand("linear", "Linear region management (stats/convert/queue/help)", HelpText.USAGE, null)

		/** `/linearstats`. */
		@JvmStatic
		fun stats() = BukkitCommand("linearstats", "Shows Linear region timing stats (per-folder + totals)", "/linearstats", HelpText.STATS)
	}
}
