package io.github.kunaigear.postcards.fabric;

import eu.pb4.polymer.resourcepack.api.PolymerResourcePackUtils;
import io.github.kunaigear.postcards.Postcards;
import io.github.kunaigear.postcards.command.CameraCommands;
import io.github.kunaigear.postcards.mixin.ChunkMapInvoker;
import io.github.kunaigear.postcards.obscura.PolymerAssetFetcher;
import io.github.kunaigear.postcards.obscura.PolymerModels;
import io.github.kunaigear.postcards.obscura.platform.Platform;
import io.github.kunaigear.postcards.obscura.renderer.ChunkMeshCache;
import io.github.kunaigear.postcards.obscura.util.MojangAssetFetcher;
import io.github.kunaigear.postcards.render.LodTerrain;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.TicketType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class PostcardsMod implements ModInitializer {
    @Override
    public void onInitialize() {
        Path dir = FabricLoader.getInstance().getConfigDir().resolve(Postcards.MOD_ID);
        moveOldConfig(dir);

        if (!FabricLoader.getInstance().isModLoaded("polymer-autohost") || !PolymerAssetFetcher.isEnabled()) {
            Platform.useAssets(new MojangAssetFetcher(FabricLoader.getInstance().getRawGameVersion(), dir, Postcards.LOGGER));
        }
        PolymerResourcePackUtils.RESOURCE_PACK_AFTER_INITIAL_CREATION_EVENT.register(builder -> Platform.useAssets(new PolymerAssetFetcher(builder)));
        Platform.setExtraModels(new PolymerModels());
        LodTerrain.setFullChunkReader((chunkMap, pos) -> ((ChunkMapInvoker) chunkMap).postcards$readChunk(pos));

        // Loads chunks around a camera while it renders. Not saved with the world.
        TicketType ticketType = Registry.register(BuiltInRegistries.TICKET_TYPE, Identifier.fromNamespaceAndPath(Postcards.MOD_ID, "render"),
                new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING));
        Postcards mod = new Postcards(dir, ticketType);

        CommandRegistrationCallback.EVENT.register((dispatcher, registries, env) -> dispatcher.getRoot().addChild(CameraCommands.build(
                (src, node, fallback) -> PermissionPredicates.require(Identifier.fromNamespaceAndPath(Postcards.MOD_ID, node), fallback).test(src))));
        ServerLifecycleEvents.SERVER_STARTING.register(Platform::setServer);
        ServerLifecycleEvents.SERVER_STARTED.register(mod::serverStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> mod.serverStopping());
        ServerTickEvents.START_SERVER_TICK.register(server -> mod.tickStarted());
        ServerTickEvents.END_SERVER_TICK.register(mod::tickEnded);
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> ChunkMeshCache.onChunkLoaded(level, chunk));
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> ChunkMeshCache.onChunkUnloaded(level, chunk.getPos()));
    }

    /** Up to 1.4.0 the mod was called Daily Cams and kept its config, cameras and renders in config/dailycams. */
    private static void moveOldConfig(Path dir) {
        Path old = dir.resolveSibling("dailycams");
        if (Files.exists(dir) || !Files.isDirectory(old)) return;
        try {
            Files.move(old, dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not move " + old + " to " + dir, e);
        }
        Postcards.LOGGER.info("Moved {} to {}", old, dir);
    }
}
