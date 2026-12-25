package io.linearmc.horizon.mixins;

import io.linearmc.save.PlayerFiles;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Advancements are written like the other files of a player. */
@Mixin(PlayerAdvancements.class)
abstract class PlayerAdvancementsMixin {
	@Redirect(method = "save", at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;newBufferedWriter(Ljava/nio/file/Path;Ljava/nio/charset/Charset;[Ljava/nio/file/OpenOption;)Ljava/io/BufferedWriter;"))
	private BufferedWriter linear$writer(Path file, Charset charset, OpenOption[] options) throws IOException {
		return PlayerFiles.writer(file, charset);
	}

	@Redirect(method = "load(Lnet/minecraft/server/ServerAdvancementManager;)V", at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;isRegularFile(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
	private boolean linear$isReadable(Path file, LinkOption[] options) {
		return PlayerFiles.isReadable(file);
	}

	@Redirect(method = "load(Lnet/minecraft/server/ServerAdvancementManager;)V", at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;"))
	private BufferedReader linear$reader(Path file, Charset charset) throws IOException {
		return PlayerFiles.reader(file, charset);
	}
}
