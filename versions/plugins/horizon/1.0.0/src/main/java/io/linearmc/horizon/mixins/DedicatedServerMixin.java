package io.linearmc.horizon.mixins;

import io.linearmc.server.StartupHost;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Converts worlds when the settings of the server are loaded, and before plugins load and worlds open. */
@Mixin(DedicatedServer.class)
abstract class DedicatedServerMixin {
	@Inject(method = "initServer", at = @At(value = "INVOKE", target = "Lio/papermc/paper/SparksFly;enableEarlyIfRequested()V"), cancellable = true)
	private void linear$start(CallbackInfoReturnable<Boolean> info) {
		if (!StartupHost.run((DedicatedServer) (Object) this)) info.setReturnValue(false);
	}
}
