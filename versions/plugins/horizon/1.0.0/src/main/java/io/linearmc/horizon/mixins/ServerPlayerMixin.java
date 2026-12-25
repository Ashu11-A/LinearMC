package io.linearmc.horizon.mixins;

import io.linearmc.server.HostSave;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A player leaves a region. Paper has neither method, and one save there has every chunk. */
@Mixin(ServerPlayer.class)
abstract class ServerPlayerMixin {
	@Inject(method = {"preChangeDimension", "respawn(Ljava/util/function/Consumer;Lorg/bukkit/event/player/PlayerRespawnEvent$RespawnReason;Z)V"}, at = @At("HEAD"), require = 0)
	private void linear$leave(CallbackInfo info) {
		HostSave.leave((ServerPlayer) (Object) this);
	}
}
