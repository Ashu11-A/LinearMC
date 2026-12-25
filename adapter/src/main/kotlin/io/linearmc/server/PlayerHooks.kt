package io.linearmc.server

import io.linearmc.save.CoupledSave
import io.linearmc.save.PlayerFiles
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.server.players.NameAndId
import net.minecraft.util.ProblemReporter
import net.minecraft.util.Util
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.storage.TagValueOutput
import org.slf4j.LoggerFactory
import org.spigotmc.SpigotConfig

/** What the player storage of the server calls to write and read the `.dat` files in its folder. */
object PlayerHooks {
	private val LOG = LoggerFactory.getLogger("LinearMC")

	/** Call it first when a player is saved. False means that the server has to write the file itself, because this thread saves no region now. */
	@JvmStatic
	fun save(folder: Path, player: Player): Boolean {
		if (!CoupledSave.isCapturing()) return false
		if (SpigotConfig.disablePlayerDataSaving) return true
		try {
			ProblemReporter.ScopedCollector(player.problemPath(), LOG).use { problems ->
				val output = TagValueOutput.createWithContext(problems, player.registryAccess())
				player.saveWithoutId(output)
				val data = ByteArrayOutputStream(8192)
				NbtIo.writeCompressed(output.buildResult(), data)
				CoupledSave.stage(folder.resolve("${player.stringUUID}.dat"), folder.resolve("${player.stringUUID}.dat_old"), data.toByteArray())
			}
		} catch (e: Exception) {
			LOG.warn("Failed to save player data for {}", player.plainTextName, e) // like the server, which keeps the previous file
		}
		return true
	}

	/** Call it before reading the file that ends in [suffix]. Returns the save that is not written yet, which is newer, or null to read the file. */
	@JvmStatic
	fun load(folder: Path, player: NameAndId, suffix: String): CompoundTag? {
		val data = CoupledSave.staged(folder.resolve("${player.id()}$suffix")) ?: return null
		return try {
			NbtIo.readCompressed(data.inputStream(), NbtAccounter.unlimitedHeap())
		} catch (e: IOException) {
			LOG.warn("Failed to read the staged player data of {}, reading the file", player.name(), e)
			null
		}
	}

	/** Use it in place of [Util.safeReplaceFile], which has a moment without the file. */
	@JvmStatic
	@Throws(IOException::class)
	fun replace(real: Path, tmp: Path, backup: Path) {
		if (PlayerFiles.isDurable()) PlayerFiles.replace(real, tmp, backup) else Util.safeReplaceFile(real, tmp, backup)
	}
}
