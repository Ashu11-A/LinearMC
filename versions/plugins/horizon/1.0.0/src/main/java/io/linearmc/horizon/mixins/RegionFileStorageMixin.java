package io.linearmc.horizon.mixins;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData;
import ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile;
import io.linearmc.flush.FolderFlush;
import io.linearmc.server.HostFiles;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Every call of the storage to the adapter. The cache is in both lookups on 26.1.2 and 26.2, and only in the first one on 26.3. */
@Mixin(RegionFileStorage.class)
abstract class RegionFileStorageMixin {
	private static final String FIND = "getRegionFile(Lnet/minecraft/world/level/ChunkPos;Z)Lnet/minecraft/world/level/chunk/storage/RegionFile;";
	private static final String FIND_EXISTING = "moonrise$getRegionFileIfExists(II)Lnet/minecraft/world/level/chunk/storage/RegionFile;";

	@Shadow
	@Final
	private Path folder;

	@Redirect(method = {FIND, FIND_EXISTING}, require = 1, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/storage/RegionFileStorage;getRegionFileName(II)Ljava/lang/String;"))
	private String linear$name(int chunkX, int chunkZ) throws IOException {
		return HostFiles.name(this.folder, chunkX, chunkZ);
	}

	// The question of 26.1.2 and 26.2, and then the one of 26.3. A server needs one of the two.
	@Group(name = "exists", min = 1)
	@Redirect(method = {FIND, FIND_EXISTING}, at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;exists(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
	private boolean linear$exists(Path path, LinkOption[] options) {
		return HostFiles.exists(path);
	}

	@Group(name = "exists", min = 1)
	@Redirect(method = {FIND, FIND_EXISTING}, at = @At(value = "INVOKE", target = "Ljava/nio/file/Files;isRegularFile(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
	private boolean linear$isRegularFile(Path path, LinkOption[] options) {
		return HostFiles.exists(path);
	}

	@Redirect(method = {FIND, FIND_EXISTING}, require = 1, at = @At(value = "NEW", target = "net/minecraft/world/level/chunk/storage/RegionFile"))
	private RegionFile linear$open(RegionStorageInfo info, Path path, Path folder, boolean sync) throws IOException {
		return HostFiles.open(info, path, folder, sync);
	}

	@Redirect(method = {FIND, FIND_EXISTING}, require = 1, at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap;getAndMoveToFirst(J)Ljava/lang/Object;"))
	private Object linear$count(Long2ObjectLinkedOpenHashMap<?> cache, long key) {
		Object cached = cache.getAndMoveToFirst(key);
		HostFiles.count(this.folder, cached);
		return cached;
	}

	@Redirect(method = {FIND, FIND_EXISTING}, require = 1, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/storage/RegionFile;close()V"))
	private void linear$retire(RegionFile evicted) throws IOException {
		HostFiles.retire(evicted);
	}

	@Redirect(method = "moonrise$startWrite", at = @At(value = "INVOKE", target = "Lca/spottedleaf/moonrise/patches/chunk_system/storage/ChunkSystemRegionFile;moonrise$startWrite(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/world/level/ChunkPos;)Lca/spottedleaf/moonrise/patches/chunk_system/io/MoonriseRegionFileIO$RegionDataController$WriteData;"))
	private WriteData linear$startWrite(ChunkSystemRegionFile file, CompoundTag tag, ChunkPos pos) throws IOException {
		return HostFiles.startWrite((RegionFile) file, tag, pos);
	}

	// At the end of whole operations. After a lookup it would give other threads the time to close the .mca file that this one is about to use.
	@Inject(method = {"moonrise$startWrite", "moonrise$readData", "moonrise$finishRead", "read(Lnet/minecraft/world/level/ChunkPos;)Lnet/minecraft/nbt/CompoundTag;"}, at = @At("RETURN"))
	private void linear$drain(CallbackInfoReturnable<?> info) {
		HostFiles.drain();
	}

	@Inject(method = {"moonrise$finishWrite", "write(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)V", "scanChunk"}, at = @At("RETURN"))
	private void linear$drain(CallbackInfo info) {
		HostFiles.drain();
	}

	@Inject(method = "flush", at = @At("HEAD"))
	private void linear$flush(CallbackInfo info) {
		FolderFlush.of(this.folder).flush(true);
	}

	// Also when closing one of the files failed, which the server throws right after.
	@Inject(method = "close", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/ExceptionCollector;throwIfPresent()V"))
	private void linear$close(CallbackInfo info) {
		HostFiles.close(this.folder);
	}
}
