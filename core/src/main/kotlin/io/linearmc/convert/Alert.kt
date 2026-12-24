package io.linearmc.convert

import io.linearmc.config.Format
import java.nio.file.Path

// The message for the operator when files of a folder could not be converted.
internal object Alert {
	private val LINE = "=".repeat(60)
	private val RULE = "-".repeat(60)

	fun text(folder: Path, converted: Int, failures: List<FileResult>, to: Format, from: From): String {
		val reverse = to == Format.ANVIL
		val pair = failures.map { "${extension(it.source)} -> ${extension(it.target)}" }.distinct().singleOrNull() ?: "mixed"
		return buildString {
			appendLine(LINE)
			appendLine("LINEAR ${if (reverse) "REVERSE " else ""}CONVERSION PROTECTION MODE")
			appendLine(LINE)
			appendLine("Folder: ${folder.toAbsolutePath()}")
			appendLine("Direction: $pair${if (reverse) " (reverse, downgrade to anvil)" else ""}")
			appendLine("Converted=$converted Validated=$converted Deleted=$converted Failed=${failures.size}")
			appendLine("Guarantee: ${if (reverse) "linear sources are NEVER deleted before reverse validation" else "sources are NEVER deleted before validation"} passes.")
			appendLine("All failed files below still have their original sources in place.")
			appendLine(RULE)
			for (file in failures) appendLine("FAILED ${if (reverse) "reverse " else ""}source=${file.source} target=${file.target} detail=${file.detail}")
			appendLine(RULE)
			appendLine("Operator next steps:")
			appendLine(" 1. Inspect each FAILED ${if (reverse) "reverse " else ""}source above (file size, readability,")
			appendLine("    disk space, permissions). Common causes: corrupt ${if (reverse) "linear" else "region"}")
			appendLine("    header, truncated chunk, full disk, read-only mount.")
			appendLine(" 2. Restore the file from backup, or free disk / fix perms.")
			if (reverse) {
				appendLine(" 3. Do NOT manually delete source files; re-run and reverse")
				appendLine("    conversion resumes automatically (unconverted sources remain).")
				appendLine(" 4. If a .mca shadow exists beside a failed linear source (reverse")
				appendLine("    shadow-pair escalation), compare chunk CONTENTS before touching")
				appendLine("    either file: equal counts do not prove redundancy.")
			} else {
				appendLine(" 3. Do NOT manually delete source files; re-run the server and")
				appendLine("    conversion resumes automatically (unconverted sources remain).")
				appendLine(" 4. If a converted shadow exists beside a failed source (shadow-pair")
				appendLine("    escalation), compare chunk CONTENTS before touching either file:")
				appendLine("    equal counts do not prove redundancy after a one-way conversion.")
			}
			if (from == From.STARTUP) {
				appendLine("Server halts for inspection (caller halts on this exception).")
			} else {
				appendLine(" 5. Re-run explicitly per failed file, e.g. /linear convert --from pumpkin --to ${if (reverse) "mca" else "linear"} (adjust --from/--to to the failed pair).")
				appendLine("The convert job recorded this failure and keeps running; sources are untouched, re-run resumes automatically.")
			}
			append(LINE)
		}
	}

	private fun extension(path: Path) = ".${"${path.fileName}".substringAfterLast('.')}"
}
