package io.linearmc.convert

import io.linearmc.config.Format
import io.linearmc.layout.LayoutReader
import io.linearmc.region.Regions
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Which files a conversion takes, the values of `--from`. */
enum class From(private vararg val kinds: From) {
	MCA, V1, V2, V3, PUMPKIN, B_LINEAR,

	/** Any `.linear` file. */
	LINEAR(V1, V2, V3, PUMPKIN),

	/** Everything but Pumpkin, which must be asked for. */
	AUTO(MCA, V1, V2, V3, B_LINEAR),

	/** Every kind, for a world that goes back to `.mca` as a whole. */
	ANY(MCA, V1, V2, V3, PUMPKIN, B_LINEAR),

	/** What a conversion at startup takes. */
	STARTUP(MCA, B_LINEAR);

	// Kind is null for a .linear file that cannot be read. It must be reported, not left out.
	internal fun accepts(kind: From?): Boolean = if (kind == null) LINEAR.kinds.any(::accepts) else kind == this || kind in kinds
}

/** One region of a folder. [source] is converted to [target], or kept for the reason in [skip]. */
class Candidate internal constructor(
	@JvmField val source: Path,
	@JvmField val target: Path,
	@JvmField val skip: String?,
	// The target itself has an old layout and must be written again.
	internal val rewrite: Boolean,
)

/** Finds the regions of a folder that a conversion would change. */
object FolderScan {
	/** Lists the regions of [folder] by name and changes nothing, so it also serves a run without `--execute`. */
	@JvmStatic
	@Throws(IOException::class)
	fun list(folder: Path, from: From, to: Format): List<Candidate> = names(folder).mapNotNull { candidate(folder.resolve(it + to.extension), from, to) }

	private fun names(folder: Path): Set<String> = Files.newDirectoryStream(folder, "r.*").use { files ->
		files.filter(Files::isRegularFile).mapNotNull { Regions.NAME.matchEntire("${it.fileName}")?.groupValues }
			.filter { (_, _, extension, suffix) -> suffix.isEmpty() || extension + suffix == "b_linear.swp" }
			.map { it[1] }.filter { name -> name.split('.').drop(1).all { it.toIntOrNull() != null } }.toSortedSet()
	}

	// Every file of the region of target, in the order in which the server looks for them. A swap alone counts as its .b_linear file.
	internal fun files(target: Path): List<Path> {
		val name = "${target.fileName}".substringBeforeLast('.')
		return Regions.EXTENSIONS.map { target.resolveSibling(name + it) }
			.filter { Files.isRegularFile(it) || Files.isRegularFile(it.resolveSibling("${it.fileName}.swp")) }
	}

	private fun candidate(target: Path, from: From, to: Format): Candidate? {
		val kinds = files(target).associateWith(::kind)
		val sources = kinds.filter { (file, kind) -> from.accepts(kind) && (file != target || kind != From.V3 && kind != From.MCA) }.keys
		if (!sources.isEmpty()) return Candidate(sources.first(), target, null, target in sources)
		val (file, kind) = kinds.entries.find { it.key != target } ?: kinds.entries.firstOrNull() ?: return null
		return Candidate(file, target, when {
			kind == From.PUMPKIN && from == From.AUTO -> "Pumpkin layout, explicit conversion needs --from pumpkin (or --from linear) for Pumpkin sources; use /linear convert --from pumpkin --to ${if (to == Format.LINEAR) "linear" else "mca"} explicit migration"
			file != target || from != From.STARTUP && to == Format.LINEAR && kind != From.V3 -> "source is $kind, job requires --from $from"
			to == Format.ANVIL -> "already anvil; no linear source"
			else -> "already converted; no source"
		}, false)
	}

	// Null when a .linear file fits no layout.
	private fun kind(file: Path): From? = when {
		isAnvil(file) -> From.MCA
		"$file".endsWith(".b_linear") -> From.B_LINEAR
		else -> try {
			From.valueOf(LayoutReader.layout(file).name)
		} catch (_: IOException) {
			null
		}
	}
}
