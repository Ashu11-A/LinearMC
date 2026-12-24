package io.linearmc.command

import io.linearmc.config.Format
import io.linearmc.convert.From

// What the arguments of /linear ask for.
internal sealed interface Action {
	data object Help : Action

	class Stats(val filter: String?) : Action

	// Named is whether --from and --to were used. Without a level the world decides.
	class Convert(val world: String, val from: From, val to: Format, val named: Boolean, val level: Int?, val threads: Int, val dryRun: Boolean) : Action

	class Queue(val op: QueueOp, val job: String) : Action
}

// The words after /linear queue. An op with a next state moves a job there from one of the others.
internal enum class QueueOp(val done: String, val next: JobState?, vararg val from: JobState) {
	LIST("", null),
	STATUS("", null),
	CLEAR("", null),
	PAUSE("paused", JobState.PAUSED, JobState.RUNNING),
	RESUME("resumed", JobState.RUNNING, JobState.PAUSED),
	CANCEL("cancelled", JobState.CANCELLED, JobState.QUEUED, JobState.RUNNING, JobState.PAUSED);

	val word = name.lowercase()
	val needsJob get() = this != LIST && this != CLEAR
}

internal class UsageError(detail: String) : Exception("$detail. ${HelpText.USAGE}\n${HelpText.HELP}")

// Reads and completes the arguments of /linear.
internal object CommandParser {
	private val HELP = listOf("help", "-h", "--help", "?")
	private val COMMANDS = listOf("stats", "convert", "queue") + HELP
	private val FLAGS = listOf("--to-linear", "--to-mca", "--level", "--threads", "--execute", "--dry-run", "--from", "--to")
	private val TARGETS = mapOf("mca" to Format.ANVIL, "linear" to Format.LINEAR)
	private val OLD_TARGETS = setOf("v1", "v2", "v3", "blinear", "b_linear", "pumpkin")
	private val SOURCES = mapOf(
		"auto" to From.AUTO, "mca" to From.MCA, "v1" to From.V1, "v2" to From.V2, "v3" to From.V3,
		"blinear" to From.B_LINEAR, "b_linear" to From.B_LINEAR, "pumpkin" to From.PUMPKIN, "linear" to From.LINEAR,
	)

	fun parse(args: Array<String>): Action {
		val command = args.firstOrNull()?.lowercase()
		return when (command) {
			null, in HELP -> if (args.size < 2) Action.Help else throw UsageError("too many args for help")
			"stats" -> if (args.size < 3) Action.Stats(args.getOrNull(1)?.let(::world)) else throw UsageError("stats takes at most one world filter")
			"convert" -> convert(args)
			"queue" -> queue(args)
			else -> throw UsageError("unknown subcommand '${args[0]}'")
		}
	}

	private fun world(text: String) = text.trim().ifEmpty { throw UsageError("missing world") }

	private fun convert(args: Array<String>): Action {
		val world = world(args.getOrNull(1) ?: throw UsageError("convert needs a world"))
		var to = Format.LINEAR
		var source: From? = null
		var target: Format? = null
		var level: Int? = null
		var threads = 1
		var dryRun = true
		var i = 2
		while (i < args.size) {
			val flag = args[i++].lowercase()
			fun value() = args.getOrNull(i++) ?: throw UsageError("$flag needs a value")
			when (flag) {
				"--to-linear" -> to = Format.LINEAR
				"--to-mca" -> to = Format.ANVIL
				"--execute" -> dryRun = false
				"--dry-run" -> dryRun = true
				"--level" -> level = value().let { number(it, 1..22) ?: throw UsageError("--level must be 1..22, got '$it'") }
				"--threads" -> threads = value().let { number(it, 1..Int.MAX_VALUE) ?: throw UsageError("--threads must be >= 1, got '$it'") }
				"--from" -> source = value().let { SOURCES[it.trim().lowercase()] ?: throw UsageError("--from must be mca|v1|v2|v3|blinear|pumpkin|linear|auto, got '$it'") }
				"--to" -> target = target(value())
				"--to-blinear", "--grid" -> throw gone(flag)
				else -> throw UsageError("unknown convert flag '${args[i - 1]}'")
			}
		}
		if (source == null && target == null) return Action.Convert(world, if (to == Format.ANVIL) From.ANY else From.AUTO, to, false, level, threads, dryRun)
		return Action.Convert(world, source ?: From.AUTO, target ?: throw UsageError("explicit convert needs --to <format>"), true, level, threads, dryRun)
	}

	private fun target(text: String): Format {
		val name = text.trim().lowercase()
		if (name in OLD_TARGETS) throw gone("--to $name")
		return TARGETS[name] ?: throw UsageError("--to must be mca|linear, got '$text'")
	}

	private fun gone(option: String) = UsageError("$option is not supported any more, because Linear files are always written as V3 with grid 8. Use --to linear")

	private fun number(text: String, range: IntRange) = text.trim().toIntOrNull()?.takeIf { it in range }

	private fun queue(args: Array<String>): Action {
		val word = args.getOrNull(1) ?: throw UsageError("queue needs an op: list|status|clear|pause|resume|cancel")
		val op = QueueOp.entries.find { it.word == word.lowercase() } ?: throw UsageError("unknown queue op '$word'")
		if (!op.needsJob && args.size > 2) throw UsageError("queue ${op.word} takes no job id")
		val job = args.getOrNull(2)?.trim().orEmpty()
		if (op.needsJob && (args.size != 3 || job.isEmpty())) throw UsageError("queue ${op.word} needs a job id")
		return Action.Queue(op, job)
	}

	// What the last argument can become.
	fun complete(args: Array<String>, worlds: () -> List<String>, jobs: () -> List<String>): List<String> {
		val command = args.firstOrNull()?.lowercase()
		val options = when {
			args.size < 2 -> COMMANDS
			args.size == 2 && (command == "stats" || command == "convert") -> worlds().sorted()
			command == "convert" -> when (args[args.size - 2].lowercase()) {
				"--level" -> (1..22).map(Int::toString)
				"--threads" -> (1..4).map(Int::toString)
				"--from" -> SOURCES.keys
				"--to" -> TARGETS.keys
				else -> FLAGS
			}
			command == "queue" && args.size == 2 -> QueueOp.entries.map { it.word }
			command == "queue" && args.size == 3 && QueueOp.entries.any { it.needsJob && it.word == args[1].lowercase() } -> jobs().sorted()
			else -> emptyList()
		}
		return options.filter { it.startsWith(args.lastOrNull().orEmpty(), ignoreCase = true) }
	}
}
