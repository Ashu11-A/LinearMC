package io.linearmc.server.mixin;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import io.linearmc.server.FakeLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Only for the tests: a {@link FakeLevel} has no chunks, so it gives the server its own ones to save. */
@Mixin(ChunkHolderManager.class)
abstract class ChunkHolderManagerMixin {
	@Inject(method = "saveAllChunks", at = @At("HEAD"), cancellable = true)
	private void saveFake(final boolean flush, final boolean shutdown, final boolean log, final boolean emergency, final CallbackInfo info) {
		FakeLevel.saveChunks(this, flush);
		info.cancel();
	}
}
