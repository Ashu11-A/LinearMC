package io.linearmc.horizon.mixins;

import io.linearmc.flush.FolderFlush;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A save with {@code flush} ends when the regions are on disk. The others are saved in the background. */
@Mixin(ServerChunkCache.class)
abstract class ServerChunkCacheMixin {
	@Inject(method = "save(Z)V", at = @At("TAIL"))
	private void linear$flush(boolean flush, CallbackInfo info) {
		if (flush) FolderFlush.flushAll(true);
	}
}
