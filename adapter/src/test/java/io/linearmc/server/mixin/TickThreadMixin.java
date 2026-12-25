package io.linearmc.server.mixin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.linearmc.server.FakePlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Only for the tests: a {@link FakePlayer} is in no region of Folia, so there every ticking thread owns it, as on Paper. */
@Mixin(TickThread.class)
abstract class TickThreadMixin {
	@Inject(method = "isTickThreadFor(Lnet/minecraft/world/entity/Entity;)Z", at = @At("HEAD"), cancellable = true)
	private static void ownFake(final Entity entity, final CallbackInfoReturnable<Boolean> info) {
		if (entity instanceof FakePlayer) info.setReturnValue(TickThread.isTickThread());
	}
}
