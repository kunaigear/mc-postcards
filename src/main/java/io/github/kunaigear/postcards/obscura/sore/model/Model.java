/*
 * Derived from Camera Obscura 2.1.4+26.3 by tomalbrc (https://github.com/tomalbrc/camera-obscura).
 * Copyright (c) 2026 tomalbrc. Modified for Postcards by kunaigear, November 2026.
 * Licensed under the GNU Affero General Public License, version 3: see LICENSE in the repository root.
 */
package io.github.kunaigear.postcards.obscura.sore.model;

import io.github.kunaigear.postcards.obscura.sore.Texture;
import org.jetbrains.annotations.Nullable;

public final class Model {
    public static final Model SKY = new Model(Mesh.skybox(Texture.generateSolid(0x7f_FFFFFF)), 1, 1);
    public final Mesh mesh;
    public float @Nullable [] skyLight;
    public float @Nullable [] blockLight;
    /**
     * Block models: for each vertex, sky light | block light << 4 (levels 0 to 15, see {@link #LEVEL}) | corner
     * shading << 8 (steps 0 to 3, see {@link #CORNER}), instead of three float arrays.
     */
    public final short @Nullable [] blockLights;

    /** A light level as the shader reads it. */
    public static final float[] LEVEL = new float[16];
    /** Minecraft's corner shading by how many of the three blocks around the corner are solid. */
    public static final float[] CORNER = new float[4];
    static {
        for (int i = 0; i < LEVEL.length; i++) LEVEL[i] = i / 15.0f;
        for (int i = 0; i < CORNER.length; i++) CORNER[i] = 1.0f - i * 0.025f;
    }

    public Model(Mesh mesh, float @Nullable [] skyLight, float @Nullable [] blockLight) {
        this.mesh = mesh;
        this.skyLight = skyLight;
        this.blockLight = blockLight;
        blockLights = null;
    }

    public Model(Mesh mesh, short[] blockLights) {
        this.mesh = mesh;
        this.blockLights = blockLights;
    }

    public Model(Mesh mesh) {
        this.mesh = mesh;
        blockLights = null;
    }

    public Model(Mesh mesh, double block, double sky) {
        this.mesh = mesh;
        blockLights = null;
        skyLight = new float[]{(float) sky};
        blockLight = new float[]{(float) block};
    }

    public float[] positions() {
        return mesh.positions;
    }

    public float[] normals() {
        return mesh.normals;
    }

    public float[] uvs() {
        return mesh.uvs;
    }

    public int[] indices() {
        return mesh.indices;
    }

    public Texture[] vertexTextures() {
        return mesh.vertexTextures;
    }

    public Texture textureForVertex(int i) {
        return mesh.textureForVertex(i);
    }
}