/*
 * Derived from Camera Obscura 2.1.4+26.3 by tomalbrc (https://github.com/tomalbrc/camera-obscura).
 * Copyright (c) 2026 tomalbrc. Modified for Postcards by kunaigear, November 2026.
 * Licensed under the GNU Affero General Public License, version 3: see LICENSE in the repository root.
 */
package io.github.kunaigear.postcards.obscura;

import eu.pb4.polymer.virtualentity.api.attachment.BlockAwareAttachment;
import eu.pb4.polymer.virtualentity.api.attachment.HolderAttachment;
import eu.pb4.polymer.virtualentity.impl.HolderAttachmentHolder;
import io.github.kunaigear.postcards.obscura.platform.Platform;
import io.github.kunaigear.postcards.obscura.renderer.ChunkMeshCache;
import io.github.kunaigear.postcards.obscura.sore.pipeline.DrawCommand;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.List;

/** Polymer's virtual entities, attached to blocks and entities. */
public final class PolymerModels implements Platform.ExtraModels {
    /**
     * Polymer finds the chunk with {@code Level.getChunk}, which off the server thread hands the lookup to the server
     * thread and waits for it: one round trip per block. Take the chunk from our own map of loaded chunks instead.
     */
    @Override
    public void renderBlock(Level level, BlockPos.MutableBlockPos pos, List<DrawCommand> commands) {
        var attachment = ChunkMeshCache.loadedChunks(level).get(ChunkPos.pack(pos.getX() >> 4, pos.getZ() >> 4)) instanceof LevelChunk chunk
                ? BlockAwareAttachment.get(chunk, pos) : null;
        if (attachment != null && attachment.holder() != null) {
            PolymerHolderRenderer.render(attachment.holder(), commands, 0);
        }
    }

    @Override
    public void renderEntity(Entity ent, List<DrawCommand> commands) {
        var holders = ((HolderAttachmentHolder) ent).polymerVE$getHolders();
        if (holders != null) {
            for (HolderAttachment holder : holders) {
                if (holder.holder() != null)
                    PolymerHolderRenderer.render(holder.holder(), commands, ent.getBbHeight());
            }
        }
    }
}
