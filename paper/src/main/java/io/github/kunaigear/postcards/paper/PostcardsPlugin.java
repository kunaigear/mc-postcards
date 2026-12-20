package io.github.kunaigear.postcards.paper;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.github.kunaigear.postcards.Postcards;
import io.github.kunaigear.postcards.command.CameraCommands;
import io.github.kunaigear.postcards.obscura.platform.Platform;
import io.github.kunaigear.postcards.obscura.renderer.ChunkMeshCache;
import io.github.kunaigear.postcards.obscura.util.MojangAssetFetcher;
import io.github.kunaigear.postcards.render.LodCache;
import io.github.kunaigear.postcards.render.LodTerrain;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.permissions.Permission;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class PostcardsPlugin extends JavaPlugin implements Listener {
    private Postcards mod;
    private MinecraftServer server;
    /** Chunks unloading whose distant terrain is still retained. */
    private final Set<Unloading> unloading = new HashSet<>();

    private record Unloading(ServerLevel level, ChunkPos pos) {}

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void onEnable() {
        server = MinecraftServer.getServer();
        var dir = getDataPath();
        Platform.setServer(server);
        Platform.useAssets(new MojangAssetFetcher(getServer().getMinecraftVersion(), dir, Postcards.LOGGER));
        LodTerrain.setFullChunkReader((chunkMap, pos) -> chunkMap.read(pos)
                .thenApplyAsync(tag -> tag.map(chunkMap::upgradeChunkTag), Util.backgroundExecutor().forName("upgradeChunk")));

        // Registries are frozen before plugins load. The ticket type needs no registry entry: it is never saved.
        mod = new Postcards(dir, new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING));

        // Paper takes vanilla argument types in plugin commands, and runs them with vanilla's command source.
        LiteralCommandNode node = CameraCommands.build(PostcardsPlugin::hasPermission);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
                event -> event.registrar().register(node, "Daily pictures from virtual cameras", List.of()));

        getServer().getPluginManager().registerEvents(this, this);
        // Chunks that loaded before the plugin did.
        for (World world : getServer().getWorlds()) {
            ServerLevel level = ((CraftWorld) world).getHandle();
            for (Chunk chunk : world.getLoadedChunks()) {
                LevelChunk loaded = level.getChunkIfLoaded(chunk.getX(), chunk.getZ());
                if (loaded != null) ChunkMeshCache.onChunkLoaded(level, loaded);
                LodCache.retain(level.dimension(), new ChunkPos(chunk.getX(), chunk.getZ()));
            }
        }
        // An empty server pauses: chunks don't load and the in-game time stands still. The scheduler still runs then.
        getServer().getScheduler().runTaskTimer(this, () -> getServer().allowPausing(this, !mod.keepsAwake()), 20, 20);
    }

    @Override
    public void onDisable() {
        if (mod != null) mod.serverStopping();
    }

    /** A permission plugin's answer for {@code postcards.<node>} if it has one, or else the op level. */
    private static boolean hasPermission(net.minecraft.commands.CommandSourceStack src, String node,
                                         net.minecraft.server.permissions.PermissionLevel fallback) {
        CommandSender sender = src.getBukkitSender();
        String permission = Postcards.MOD_ID + "." + node;
        return sender.isPermissionSet(permission) ? sender.hasPermission(permission)
                : src.permissions().hasPermission(new Permission.HasCommandLevel(fallback));
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        mod.serverStarted(server);
    }

    @EventHandler
    public void onTickStart(ServerTickStartEvent event) {
        mod.tickStarted();
    }

    @EventHandler
    public void onTickEnd(ServerTickEndEvent event) {
        mod.tickEnded(server);
        // Moonrise drops a chunk's holder only after handing its last save to the chunk IO.
        unloading.removeIf(u -> {
            if (u.level.getChunkSource().chunkMap.getVisibleChunkIfPresent(u.pos.pack()) != null) return false;
            LodCache.release(u.level.dimension(), u.pos);
            return true;
        });
    }

    /** Paper has no event for chunk saves, so a loaded chunk's distant terrain is never cached. */
    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        ServerLevel level = ((CraftWorld) event.getWorld()).getHandle();
        ChunkPos pos = new ChunkPos(event.getChunk().getX(), event.getChunk().getZ());
        LodCache.retain(level.dimension(), pos);
        unloading.remove(new Unloading(level, pos));
        LevelChunk chunk = level.getChunkIfLoaded(pos.x(), pos.z());
        if (chunk != null) ChunkMeshCache.onChunkLoaded(level, chunk);
    }

    /** Fired when the chunk stops being accessible. Moonrise can keep it, unsaved, for a while after. */
    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent event) {
        ServerLevel level = ((CraftWorld) event.getWorld()).getHandle();
        ChunkPos pos = new ChunkPos(event.getChunk().getX(), event.getChunk().getZ());
        ChunkMeshCache.onChunkUnloaded(level, pos);
        unloading.add(new Unloading(level, pos));
    }
}
