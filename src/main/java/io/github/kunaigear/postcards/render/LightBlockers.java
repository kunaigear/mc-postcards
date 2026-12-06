package io.github.kunaigear.postcards.render;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * What stops sunlight, for the shaders' shadow rays: one byte per block, worked out for a chunk section the first
 * time a ray enters it. Rays take millions of steps, and looking each one up in its chunk was most of their cost.
 * Sees the blocks Camera Obscura sees, and lives for one render. Each thread reads it through its own {@link #view}.
 */
final class LightBlockers {
    static final byte CLEAR = 0, LEAVES = 1, OPAQUE = 2;
    /** Sections made of one kind only. */
    private static final byte[][] UNIFORM = {{CLEAR}, {LEAVES}, {OPAQUE}};

    private final Long2ReferenceOpenHashMap<ChunkAccess> chunks;
    /** Shared by the views: guarded by itself once they exist. */
    private final Long2ObjectOpenHashMap<byte[]> sections = new Long2ObjectOpenHashMap<>();
    private final int minSection, maxSection;
    /** See {@link #aim}: a square of chunks from (originCx, originCz), and the reach boxes' highest blockers. */
    private int originCx, originCz, size, stepX, stepZ;
    private int[][] reach;

    LightBlockers(Level level) {
        chunks = LoadedChunks.of(level);
        minSection = level.getMinSectionY();
        maxSection = level.getMaxSectionY();
    }

    /**
     * Prepares {@link #reachTop} for rays heading (dx, dz) horizontally, from chunks within {@code radius} of chunk
     * (cx, cz), that take at most {@code maxSteps} steps.
     */
    void aim(double dx, double dz, int maxSteps, int cx, int cz, int radius) {
        stepX = dx > 0 ? 1 : dx < 0 ? -1 : 0;
        stepZ = dz > 0 ? 1 : dz < 0 ? -1 : 0;
        originCx = cx - radius;
        originCz = cz - radius;
        size = 2 * radius + 1;
        // Highest block that may stop light in each chunk, to the top of its section; unknown outside the square.
        int[] top = new int[size * size];
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) top[z * size + x] = columnTop(originCx + x, originCz + z);
        }
        // reach[r]: the highest of those in the box of r chunks towards the light from each chunk.
        reach = new int[(maxSteps >> 4) + 2][];
        reach[0] = top;
        int[] row = top;
        for (int r = 1; r < reach.length; r++) {
            int[] nextRow = new int[size * size], box = new int[size * size];
            for (int z = 0; z < size; z++) {
                for (int x = 0; x < size; x++) {
                    int i = z * size + x;
                    nextRow[i] = Math.max(row[i], at(top, x + r * stepX, z));
                }
            }
            for (int z = 0; z < size; z++) {
                for (int x = 0; x < size; x++) {
                    int m = Integer.MIN_VALUE;
                    for (int k = 0; k <= (stepZ == 0 ? 0 : r); k++) m = Math.max(m, at(nextRow, x, z + k * stepZ));
                    box[z * size + x] = m;
                }
            }
            reach[r] = box;
            row = nextRow;
        }
    }

    /**
     * The highest a block that stops light can be anywhere a ray towards the light from block column (x, z) gets
     * in {@code steps} more voxel steps. {@link Integer#MAX_VALUE} where that isn't known.
     */
    int reachTop(int x, int z, int steps) {
        int gx = (x >> 4) - originCx, gz = (z >> 4) - originCz;
        if (reach == null || gx < 0 || gz < 0 || gx >= size || gz >= size) return Integer.MAX_VALUE;
        // Each step moves one block along one axis, so the ray stays within this many chunks towards the light.
        int r = Math.max(Math.abs(((x + steps * stepX) >> 4) - (x >> 4)), Math.abs(((z + steps * stepZ) >> 4) - (z >> 4)));
        return r < reach.length ? reach[r][gz * size + gx] : Integer.MAX_VALUE;
    }

    private int at(int[] grid, int x, int z) {
        return x < 0 || z < 0 || x >= size || z >= size ? Integer.MAX_VALUE : grid[z * size + x];
    }

    private int columnTop(int cx, int cz) {
        ChunkAccess chunk = chunks.get(ChunkPos.pack(cx, cz));
        if (chunk == null) return Integer.MIN_VALUE;
        for (int i = chunk.getSectionsCount() - 1; i >= 0; i--) {
            int sy = chunk.getSectionYFromSectionIndex(i);
            if (sy < minSection || sy > maxSection) continue;
            LevelChunkSection section = chunk.getSection(i);
            if (!section.hasOnlyAir() && section.maybeHas(state -> kind(state) != CLEAR)) return SectionPos.sectionToBlockCoord(sy) + 15;
            // Rays read this section as clear from now on too, even if a block is placed there during the render.
            sections.putIfAbsent(SectionPos.asLong(cx, sy, cz), UNIFORM[CLEAR]);
        }
        return Integer.MIN_VALUE;
    }

    static byte kind(BlockState state) {
        if (state.isAir()) return CLEAR;
        if (state.getBlock() instanceof LeavesBlock) return LEAVES;
        return state.canOcclude() ? OPAQUE : CLEAR;
    }

    /** Reads for one thread. Make all views after {@link #aim}. */
    View view() {
        return new View();
    }

    final class View {
        /** The sections this thread has used, so it rarely needs the shared map's lock. */
        private final Long2ObjectOpenHashMap<byte[]> known = new Long2ObjectOpenHashMap<>();
        private long lastKey = Long.MIN_VALUE;
        private byte[] last;

        byte at(int x, int y, int z) {
            long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
            if (key != lastKey) {
                last = known.get(key);
                if (last == null) {
                    last = shared(key, x >> 4, y >> 4, z >> 4);
                    known.put(key, last);
                }
                lastKey = key;
            }
            return last.length == 1 ? last[0] : last[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)];
        }

        int reachTop(int x, int z, int steps) {
            return LightBlockers.this.reachTop(x, z, steps);
        }
    }

    private byte[] shared(long key, int sx, int sy, int sz) {
        byte[] kinds;
        synchronized (sections) {
            kinds = sections.get(key);
        }
        if (kinds != null) return kinds;
        // Worked out outside the lock: another thread may do the same section meanwhile, with the same result.
        kinds = section(sx, sy, sz);
        synchronized (sections) {
            byte[] other = sections.putIfAbsent(key, kinds);
            return other != null ? other : kinds;
        }
    }

    private byte[] section(int sx, int sy, int sz) {
        ChunkAccess chunk = chunks.get(ChunkPos.pack(sx, sz));
        // Camera Obscura reads unloaded chunks and the space outside the world as air.
        if (chunk == null || sy < minSection || sy > maxSection) return UNIFORM[CLEAR];
        LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
        if (section.hasOnlyAir()) return UNIFORM[CLEAR];
        for (byte k = CLEAR; k <= OPAQUE; k++) {
            byte kind = k;
            if (!section.maybeHas(state -> kind(state) != kind)) return UNIFORM[kind];
        }
        byte[] kinds = new byte[4096];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) kinds[(y << 8) | (z << 4) | x] = kind(section.getBlockState(x, y, z));
            }
        }
        return kinds;
    }
}
