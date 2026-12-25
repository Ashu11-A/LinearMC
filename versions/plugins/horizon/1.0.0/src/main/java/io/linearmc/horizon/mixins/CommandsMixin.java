package io.linearmc.horizon.mixins;

import com.mojang.brigadier.CommandDispatcher;
import io.linearmc.server.RegionSave;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.commands.SaveAllCommand;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Registers {@code save-all} on Folia, which leaves it out. */
@Mixin(Commands.class)
abstract class CommandsMixin {
	@Shadow
	@Final
	private CommandDispatcher<CommandSourceStack> dispatcher;

	@Inject(method = "<init>(Lnet/minecraft/commands/Commands$CommandSelection;Lnet/minecraft/commands/CommandBuildContext;Z)V", at = @At("RETURN"), require = 0)
	private void linear$saveAll(Commands.CommandSelection selection, CommandBuildContext context, boolean modern, CallbackInfo info) {
		if (RegionSave.hasRegions() && selection != Commands.CommandSelection.INTEGRATED && this.dispatcher.getRoot().getChild("save-all") == null) SaveAllCommand.register(this.dispatcher);
	}
}
