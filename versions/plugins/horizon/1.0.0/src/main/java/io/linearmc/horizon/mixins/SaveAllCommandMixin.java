package io.linearmc.horizon.mixins;

import com.mojang.brigadier.Command;
import io.linearmc.server.RegionSave;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.SaveAllCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** {@code save-all}: the first hook on Folia and CanvasMC, the second one on Paper. */
@Mixin(SaveAllCommand.class)
abstract class SaveAllCommandMixin {
	@Inject(method = "saveAll(Lnet/minecraft/commands/CommandSourceStack;Z)I", at = @At("HEAD"), cancellable = true, require = 0)
	private static void linear$run(CommandSourceStack source, boolean flush, CallbackInfoReturnable<Integer> info) {
		if (!RegionSave.hasRegions()) return;
		source.sendSuccess(() -> Component.translatable("commands.save.saving"), false);
		RegionSave.run(source, flush);
		info.setReturnValue(Command.SINGLE_SUCCESS);
	}

	@Redirect(method = "saveAll", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;saveEverything(ZZZ)Z"), require = 0)
	private static boolean linear$saveEverything(MinecraftServer server, boolean silent, boolean flush, boolean force) {
		return RegionSave.saveEverything(server, silent, flush, force);
	}
}
