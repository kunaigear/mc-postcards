/*
 * Derived from Camera Obscura 2.1.4+26.3 by tomalbrc (https://github.com/tomalbrc/camera-obscura).
 * Copyright (c) 2026 tomalbrc. Modified for Postcards by kunaigear, November 2026.
 * Licensed under the GNU Affero General Public License, version 3: see LICENSE in the repository root.
 */
package io.github.kunaigear.postcards.obscura.platform;

import io.github.kunaigear.postcards.Postcards;
import io.github.kunaigear.postcards.obscura.color.BlockColors;
import io.github.kunaigear.postcards.obscura.sore.pipeline.DrawCommand;
import io.github.kunaigear.postcards.obscura.util.BuiltinEntityModels;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** What the renderer needs from the running server: game assets, registries and models that only a mod loader knows about. */
public final class Platform {
    /** Models drawn on top of the vanilla ones, such as Polymer's virtual entities on Fabric. */
    public interface ExtraModels {
        void renderBlock(Level level, BlockPos.MutableBlockPos pos, List<DrawCommand> commands);

        void renderEntity(Entity ent, List<DrawCommand> commands);
    }

    private static volatile AssetFetcher assets;
    private static volatile CompletableFuture<Void> assetsReady;
    private static volatile MinecraftServer server;
    private static volatile ExtraModels extraModels;

    private Platform() {}

    /** Reads game assets from {@code fetcher} from now on, once it has initialized. */
    public static void useAssets(AssetFetcher fetcher) {
        assets = fetcher;
        assetsReady = fetcher.initialize().thenRun(() -> {
            BlockColors.init();
            BuiltinEntityModels.initModels();
        });
    }

    /** Blocks until the game assets can be read: the first start downloads them. */
    public static void awaitAssets() {
        CompletableFuture<Void> ready = assetsReady;
        if (ready == null) throw new IllegalStateException("no game assets yet");
        try {
            ready.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("stopped while waiting for the game assets");
        } catch (ExecutionException e) {
            throw new CompletionException(e.getCause());
        }
    }

    public static void setServer(MinecraftServer minecraftServer) {
        server = minecraftServer;
    }

    public static void setExtraModels(ExtraModels models) {
        extraModels = models;
    }

    public static Logger getLogger() {
        return Postcards.LOGGER;
    }

    public static AssetFetcher getAssetFetcher() {
        return assets;
    }

    public static MinecraftServer getMinecraftServer() {
        return server;
    }

    public static RegistryAccess getRegistryAccess() {
        return server.registryAccess();
    }

    public static void renderBlock(Level level, BlockPos.MutableBlockPos pos, List<DrawCommand> commands) {
        ExtraModels models = extraModels;
        if (models != null) models.renderBlock(level, pos, commands);
    }

    public static void renderEntity(Entity ent, List<DrawCommand> commands) {
        ExtraModels models = extraModels;
        if (models != null) models.renderEntity(ent, commands);
    }
}
