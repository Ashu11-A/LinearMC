package io.linearmc.horizon.mixins;

import io.linearmc.server.HostFiles;
import java.io.File;
import java.io.FilenameFilter;
import java.io.IOException;
import java.nio.file.Path;
import java.util.regex.Pattern;
import net.minecraft.util.worldupdate.RegionStorageUpgrader;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Lets the upgrader see regions in every format. */
@Mixin(RegionStorageUpgrader.class)
abstract class RegionStorageUpgraderMixin {
	@Redirect(method = "getAllChunkPositions", at = @At(value = "INVOKE", target = "Ljava/io/File;listFiles(Ljava/io/FilenameFilter;)[Ljava/io/File;"))
	private static File[] linear$list(File folder, FilenameFilter anvil) {
		return HostFiles.list(folder);
	}

	@Redirect(method = "getAllChunkPositions", at = @At(value = "FIELD", target = "Lnet/minecraft/util/worldupdate/RegionStorageUpgrader;REGEX:Ljava/util/regex/Pattern;"))
	private static Pattern linear$name() {
		return HostFiles.NAME;
	}

	@Redirect(method = "getAllChunkPositions", at = @At(value = "NEW", target = "net/minecraft/world/level/chunk/storage/RegionFile"))
	private static RegionFile linear$open(RegionStorageInfo info, Path path, Path folder, boolean sync) throws IOException {
		return HostFiles.open(info, path, folder, sync);
	}
}
