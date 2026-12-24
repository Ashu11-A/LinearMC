package io.linearmc.command

/** What the commands say about themselves, and their permission nodes. */
object HelpText {
	/** The only node that gives `/linearstats`. It gives `/linear stats` too. */
	const val STATS = "linear.command.linearstats"

	/** Everything under `/linear`. */
	const val BASE = "linear.command.linear"
	const val CONVERT = "linear.command.convert"
	const val QUEUE = "linear.command.queue"

	const val USAGE = "Usage: /linear stats [world] | /linear convert <world> [--to-linear|--to-mca] " +
		"[--from mca|v1|v2|v3|blinear|pumpkin|linear|auto] [--to mca|linear] [--level 1..22] [--threads N] [--execute|--dry-run] | " +
		"/linear queue list|status|clear|pause|resume|cancel [jobId] | /linear help"

	internal const val HELP = "Linear in plain words:\n" +
		"  /linear stats [world] - See how your saves are doing.\n" +
		"  /linear convert <world> - Copy old saves to new faster saves. Practice run, nothing changed, unless you add --execute.\n" +
		" Add --to-mca to copy new saves back to old.\n" +
		" Add --from auto|mca|v1|v2|v3|blinear|pumpkin|linear with --to mca|linear to copy only one kind of file" +
		" (--from linear matches any .linear layout V1/V2/V3/PUMPKIN; --to linear always writes V3).\n" +
		"  /linear queue list - See all jobs and how far each one got.\n" +
		"  /linear queue status <id> - See one job in plain words. The first 8 letters of the id are enough.\n" +
		"  /linear queue pause|resume|cancel <id> - Hold, restart, or stop a job. The first 8 letters of the id are enough.\n" +
		"  /linear queue clear - Forget jobs that are done.\n" +
		"  /linear help - Show this help.\n" +
		"Your old files are still there until a job finishes."

	internal const val PUMPKIN = "Pumpkin (.linear wire-2) files convert to V3 only with /linear convert <world> --from pumpkin --to linear --execute, " +
		"or when the game changes them. The old file is kept in linear-legacy/. Startup never rewrites Pumpkin files."

	internal const val EMPTY = "linearstats: no Linear folders tracked (no linear I/O yet)."

	/** The answer to a user without permission for [command]. */
	@JvmStatic
	fun denied(command: String) = "You do not have permission to use $command."
}
