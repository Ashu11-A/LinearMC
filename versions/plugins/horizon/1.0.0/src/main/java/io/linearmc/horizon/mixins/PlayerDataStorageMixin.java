package io.linearmc.horizon.mixins;

import io.linearmc.save.PlayerFiles;
import io.linearmc.server.PlayerHooks;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The {@code .dat} files of the players. */
@Mixin(PlayerDataStorage.class)
abstract class PlayerDataStorageMixin {
	private static final String LOAD = "load(Lnet/minecraft/server/players/NameAndId;Ljava/lang/String;)Ljava/util/Optional;";

	@Shadow
	@Final
	private File playerDir;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void linear$quarantine(CallbackInfo info) {
		PlayerFiles.quarantine(this.playerDir.toPath());
	}

	@Inject(method = "save(Lnet/minecraft/world/entity/player/Player;)V", at = @At("HEAD"), cancellable = true)
	private void linear$save(Player player, CallbackInfo info) {
		if (PlayerHooks.save(this.playerDir.toPath(), player)) info.cancel();
	}

	@Redirect(method = "save", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Util;safeReplaceFile(Ljava/nio/file/Path;Ljava/nio/file/Path;Ljava/nio/file/Path;)V"))
	private void linear$replace(Path real, Path tmp, Path backup) throws IOException {
		PlayerHooks.replace(real, tmp, backup);
	}

	@Inject(method = LOAD, at = @At("HEAD"), cancellable = true)
	private void linear$load(NameAndId player, String suffix, CallbackInfoReturnable<Optional<CompoundTag>> info) {
		CompoundTag data = PlayerHooks.load(this.playerDir.toPath(), player, suffix);
		if (data != null) info.setReturnValue(Optional.of(data));
	}

	@Inject(method = LOAD, at = @At("RETURN"))
	private void linear$warn(NameAndId player, String suffix, CallbackInfoReturnable<Optional<CompoundTag>> info) {
		if (suffix.equals(".dat_old") && info.getReturnValue().isPresent()) PlayerFiles.warnFallback(player.name(), player.id());
	}
}
