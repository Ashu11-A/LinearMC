package io.linearmc.horizon.mixins;

import io.linearmc.server.HostSave;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** {@code Player#saveData} saves the chunks of the player too. */
@Mixin(CraftPlayer.class)
abstract class CraftPlayerMixin {
	@Redirect(method = "saveData()V", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/PlayerDataStorage;save(Lnet/minecraft/world/entity/player/Player;)V"))
	private void linear$save(PlayerDataStorage storage, Player player) {
		HostSave.save((ServerPlayer) player, () -> storage.save(player));
	}
}
