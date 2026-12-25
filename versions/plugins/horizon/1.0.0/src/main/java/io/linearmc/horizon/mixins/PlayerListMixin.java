package io.linearmc.horizon.mixins;

import io.linearmc.server.HostSave;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** A player who quits is saved after the chunks around. */
@Mixin(PlayerList.class)
abstract class PlayerListMixin {
	@Shadow
	protected abstract void save(ServerPlayer player);

	@Redirect(method = "remove(Lnet/minecraft/server/level/ServerPlayer;Lnet/kyori/adventure/text/Component;)Lnet/kyori/adventure/text/Component;", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;save(Lnet/minecraft/server/level/ServerPlayer;)V"))
	private void linear$save(PlayerList players, ServerPlayer player) {
		HostSave.save(player, () -> this.save(player));
	}
}
