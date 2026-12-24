package io.linearmc.command

import io.linearmc.config.Config
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Who runs a command. */
interface CommandUser {
	/** Shows a message, which can have line breaks and `§` color codes. A conversion calls it from another thread, maybe after the user left. */
	fun send(line: String)

	fun can(permission: String): Boolean
}

/** The worlds of the server. */
interface CommandHost {
	fun worlds(): List<String>

	/** The storage folders of a world, or null when there is no such world. */
	fun folders(world: String): List<Path>?
}

/** The commands `/linear` and `/linearstats`. A server has one, because it keeps the conversion jobs. */
class LinearCommand(private val host: CommandHost) {
	private val queue = JobQueue()

	/** Whether the user can use some part of `/linear`. */
	fun allows(user: CommandUser): Boolean = user.can(HelpText.BASE) || user.can(HelpText.CONVERT) || user.can(HelpText.QUEUE) || user.can(HelpText.STATS)

	/** Runs `/linear` with [args]. */
	fun run(user: CommandUser, args: Array<String>) {
		if (!allows(user)) return user.send(HelpText.denied("linear"))
		val action = try {
			CommandParser.parse(args)
		} catch (e: UsageError) {
			return user.send("${e.message}")
		}
		when (action) {
			is Action.Help -> { user.send(HelpText.HELP); user.send(HelpText.PUMPKIN) }
			is Action.Stats -> guard(user, HelpText.STATS, "linearstats") { StatsView.lines(action.filter).forEach(user::send) }
			is Action.Convert -> guard(user, HelpText.CONVERT, "linear convert") { convert(user, action) }
			is Action.Queue -> guard(user, HelpText.QUEUE, "linear queue") { queue(user, action) }
		}
	}

	private inline fun guard(user: CommandUser, permission: String, name: String, action: () -> Unit) =
		if (user.can(permission) || user.can(HelpText.BASE)) action() else user.send(HelpText.denied(name))

	/** Runs `/linearstats`. [filter] is part of a folder path. */
	fun stats(user: CommandUser, filter: String?) =
		if (user.can(HelpText.STATS)) StatsView.lines(filter?.ifEmpty { null }).forEach(user::send) else user.send(HelpText.denied("linearstats"))

	/** Completes the last one of [args]. For `/linearstats` pass `stats` before its argument. */
	fun complete(user: CommandUser, args: Array<String>): List<String> =
		if (allows(user)) CommandParser.complete(args, host::worlds) { queue.list().map { it.id } } else emptyList()

	private fun convert(user: CommandUser, request: Action.Convert) {
		val folders = (host.folders(request.world) ?: return user.send("Unknown world '${request.world}'.")).filter(Files::isDirectory)
		if (folders.isEmpty()) return user.send("No region folder for world '${request.world}'.")
		val level = Config.level(folders.first(), request.level)
		request.level?.let(Config::overrideLine)?.let(user::send)
		try {
			queue.submit(ConvertJob(request, folders, level), user)
		} catch (e: IOException) {
			user.send("${e.message}")
		}
	}

	private fun queue(user: CommandUser, action: Action.Queue) {
		when (action.op) {
			QueueOp.LIST -> return queue.list().map { it.listLine() }.ifEmpty { listOf("No jobs yet.") }.forEach(user::send)
			QueueOp.CLEAR -> return user.send("Cleared ${queue.clear()} terminal convert job(s).")
			else -> {}
		}
		val found = queue.find(action.job)
		if (action.job.length < 4 || found.size > 1) return user.send("Ambiguous id, use full id. See /linear queue list.")
		val job = found.firstOrNull() ?: return user.send("No job ${action.job}. See /linear queue list.")
		if (action.op == QueueOp.STATUS) return (listOf(job.statusLine()) + job.detailLines()).forEach(user::send)
		try {
			job.change(action.op)
			user.send("Job ${job.id} ${action.op.done}.")
		} catch (e: IllegalStateException) {
			user.send("${e.message}")
		}
	}
}
