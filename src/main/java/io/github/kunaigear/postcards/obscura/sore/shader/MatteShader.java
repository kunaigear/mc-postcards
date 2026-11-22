/*
 * Derived from Camera Obscura 2.1.4+26.3 by tomalbrc (https://github.com/tomalbrc/camera-obscura).
 * Copyright (c) 2026 tomalbrc. Modified for Postcards by kunaigear, November 2026.
 * Licensed under the GNU Affero General Public License, version 3: see LICENSE in the repository root.
 */
package io.github.kunaigear.postcards.obscura.sore.shader;

import io.github.kunaigear.postcards.obscura.sore.Uniforms;
import io.github.kunaigear.postcards.obscura.sore.model.Model;
import net.minecraft.util.ARGB;
import org.joml.Vector4d;

public final class MatteShader implements Shader {
    private static final Vector4d LOCAL = new Vector4d();
    /** i / 255 for 8-bit channels, as double and as float division, to save a division per channel. */
    private static final double[] UNIT = new double[256];
    private static final float[] UNIT_F = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            UNIT[i] = i / 255.0;
            UNIT_F[i] = i / 255.0f;
        }
    }

    @Override
    public void vertex(Model model, int index, Uniforms uniforms, VertexOut out) {
        int p = index * 3;
        Vector4d localPos = LOCAL.set(model.positions()[p], model.positions()[p + 1], model.positions()[p + 2], 1.0f);
        Shader.populateVertexCommon(model, index, uniforms, out, localPos);
    }

    @Override
    public int fragment(FragmentIn in, Uniforms uniforms) {
        return shade(in, uniforms, in.texture.sampleAnimated(in.u, in.v, uniforms.time));
    }

    /** {@link #fragment} with the texel at the fragment's texture coordinates already sampled. */
    public static int shade(FragmentIn in, Uniforms uniforms, int tex) {
        double nx = Math.abs(in.localNormalX);
        double ny = in.localNormalY;
        double nz = Math.abs(in.localNormalZ);
        double faceLight = 0.9f;

        if (in.shade) {
            if (ny > 0.5f) faceLight = 0.9f;
            else if (ny < -0.5f) faceLight = 0.6f;
            else if (nz > nx) faceLight = 0.8f;
            else faceLight = 0.7f;
        }

        double effectiveSky = Math.max(uniforms.skyLight * in.skyLight, 0.0f);
        double ambientLight = Math.min(1.0, in.blockLight + effectiveSky);
        ambientLight = Math.max(ambientLight, 0.1);

        double light = (ambientLight - Math.min(1.0, 0.8f - 0.9f * in.ao)) * faceLight;
        in.texel = tex;

        int alpha = (tex >>> 24) & 0xFF;
        double texR = UNIT[(tex >> 16) & 0xFF];
        double texG = UNIT[(tex >> 8) & 0xFF];
        double texB = UNIT[tex & 0xFF];

        double r = texR * light * UNIT[ARGB.red(in.tint)];
        double g = texG * light * UNIT[ARGB.green(in.tint)];
        double b = texB * light * UNIT[ARGB.blue(in.tint)];

        double dx = in.worldX - uniforms.cameraPos.x, dy = in.worldY - uniforms.cameraPos.y, dz = in.worldZ - uniforms.cameraPos.z;
        double dist2 = dx * dx + dy * dy + dz * dz;

        // Nearer than where the fog starts, the factor below is at least 1 and clamps to exactly 1.
        double fogFactor;
        if (uniforms.fogEnd > uniforms.fogStart && uniforms.fogStart >= 0 && dist2 <= uniforms.fogStart * uniforms.fogStart) {
            fogFactor = 1.0;
        } else {
            double dist = Math.sqrt(dist2);
            fogFactor = dist <= uniforms.fogStart && uniforms.fogEnd > uniforms.fogStart ? 1.0
                    : (uniforms.fogEnd - dist) / (uniforms.fogEnd - uniforms.fogStart);
        }
        fogFactor = Math.clamp(fogFactor, 0.0f, 1.0f);

        int fogColor = uniforms.fogColor;
        double fogR = UNIT_F[ARGB.red(fogColor)];
        double fogG = UNIT_F[ARGB.green(fogColor)];
        double fogB = UNIT_F[ARGB.blue(fogColor)];

        double finalR = (r * fogFactor + fogR * (1.0f - fogFactor));
        double finalG = (g * fogFactor + fogG * (1.0f - fogFactor));
        double finalB = (b * fogFactor + fogB * (1.0f - fogFactor));

        int finalR255 = Shader.clamp255(finalR);
        int finalG255 = Shader.clamp255(finalG);
        int finalB255 = Shader.clamp255(finalB);

        return (alpha << 24) | (finalR255 << 16) | (finalG255 << 8) | finalB255;
    }
}