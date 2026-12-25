package io.linearmc.horizon.mixins;

import io.linearmc.server.HostSave;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The stop, {@code save-off} and the periodic save of players. */
@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
	@Inject(method = "stopServer", at = @At("HEAD"))
	private void linear$beginStop(CallbackInfo info) {
		HostSave.beginStop();
	}

	// After the last chunk write, which is in stopServer on Paper and in stopPart2 on Folia and CanvasMC.
	@Inject(method = {"stopServer", "stopPart2"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;onServerExit()V"), require = 1)
	private void linear$finishStop(CallbackInfo info) {
		HostSave.finishStop();
	}

	@Inject(method = "setAutoSave(Z)Z", at = @At("RETURN"))
	private void linear$autoSave(boolean enabled, CallbackInfoReturnable<Boolean> info) {
		HostSave.autoSaveChanged((MinecraftServer) (Object) this, enabled, info.getReturnValueZ());
	}

	@Redirect(method = "tickServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;saveAll(I)V"))
	private void linear$savePlayers(PlayerList players, int interval) {
		HostSave.savePlayers((MinecraftServer) (Object) this, players, interval);
	}
}
