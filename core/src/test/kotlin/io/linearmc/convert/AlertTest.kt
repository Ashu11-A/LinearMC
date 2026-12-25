package io.linearmc.convert

import io.linearmc.config.Format
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// Operators read this text and search for it, so every line is compared.
class AlertTest {
	private val folder = Path.of("/world/region")

	private fun failure(source: String, target: String, detail: String = "boom") = FileResult(Path.of(source), Path.of(target), Step.FAILED, detail)

	@Test
	fun startup() = assertEquals(
		"""
		============================================================
		LINEAR CONVERSION PROTECTION MODE
		============================================================
		Folder: /world/region
		Direction: .mca -> .linear
		Converted=7 Validated=7 Deleted=7 Failed=2
		Guarantee: sources are NEVER deleted before validation passes.
		All failed files below still have their original sources in place.
		------------------------------------------------------------
		FAILED source=r.0.0.mca target=r.0.0.linear detail=boom
		FAILED source=r.1.0.mca target=r.1.0.linear detail=disk full
		------------------------------------------------------------
		Operator next steps:
		 1. Inspect each FAILED source above (file size, readability,
		    disk space, permissions). Common causes: corrupt region
		    header, truncated chunk, full disk, read-only mount.
		 2. Restore the file from backup, or free disk / fix perms.
		 3. Do NOT manually delete source files; re-run the server and
		    conversion resumes automatically (unconverted sources remain).
		 4. If a converted shadow exists beside a failed source (shadow-pair
		    escalation), compare chunk CONTENTS before touching either file:
		    equal counts do not prove redundancy after a one-way conversion.
		Server halts for inspection (caller halts on this exception).
		============================================================
		""".trimIndent(),
		Alert.text(folder, 7, listOf(failure("r.0.0.mca", "r.0.0.linear"), failure("r.1.0.mca", "r.1.0.linear", "disk full")), Format.LINEAR, From.STARTUP),
	)

	@Test
	fun reverseJob() = assertEquals(
		"""
		============================================================
		LINEAR REVERSE CONVERSION PROTECTION MODE
		============================================================
		Folder: /world/region
		Direction: .b_linear -> .mca (reverse, downgrade to anvil)
		Converted=0 Validated=0 Deleted=0 Failed=1
		Guarantee: linear sources are NEVER deleted before reverse validation passes.
		All failed files below still have their original sources in place.
		------------------------------------------------------------
		FAILED reverse source=r.0.0.b_linear target=r.0.0.mca detail=boom
		------------------------------------------------------------
		Operator next steps:
		 1. Inspect each FAILED reverse source above (file size, readability,
		    disk space, permissions). Common causes: corrupt linear
		    header, truncated chunk, full disk, read-only mount.
		 2. Restore the file from backup, or free disk / fix perms.
		 3. Do NOT manually delete source files; re-run and reverse
		    conversion resumes automatically (unconverted sources remain).
		 4. If a .mca shadow exists beside a failed linear source (reverse
		    shadow-pair escalation), compare chunk CONTENTS before touching
		    either file: equal counts do not prove redundancy.
		 5. Re-run explicitly per failed file, e.g. /linear convert --from pumpkin --to mca (adjust --from/--to to the failed pair).
		The convert job recorded this failure and keeps running; sources are untouched, re-run resumes automatically.
		============================================================
		""".trimIndent(),
		Alert.text(folder, 0, listOf(failure("r.0.0.b_linear", "r.0.0.mca")), Format.ANVIL, From.AUTO),
	)

	@Test
	fun forwardJob() {
		val text = Alert.text(folder, 0, listOf(failure("r.0.0.mca", "r.0.0.linear"), failure("r.1.0.b_linear", "r.1.0.linear")), Format.LINEAR, From.AUTO)
		assertTrue("\nDirection: mixed\n" in text)
		assertTrue("--from pumpkin --to linear (adjust" in text)
		assertTrue("keeps running" in text && "Server halts" !in text)
	}
}
