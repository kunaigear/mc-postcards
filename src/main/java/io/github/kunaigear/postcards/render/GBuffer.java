package io.github.kunaigear.postcards.render;

import io.github.kunaigear.postcards.obscura.sore.Uniforms;
import io.github.kunaigear.postcards.obscura.sore.shader.FragmentIn;
import net.minecraft.util.ARGB;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

/**
 * Surface data recorded while Camera Obscura draws the frame, for the "realistic" shader: what each pixel shows
 * without Camera Obscura's lighting (texture colour, normal, sky and block light, ambient occlusion), so the shader
 * can light it again from scratch.
 * <p>
 * One sample per output pixel is kept. For opaque surfaces it's the sample nearest the centre of the pixel's
 * supersampled block that shows one ({@link #opaqueSample}), so a thin edge isn't lost when the centre sample misses
 * it; translucent surfaces use the centre sample. The frontmost opaque surface and the frontmost translucent one
 * (water, glass) are kept separately.
 * Only active on the render thread while {@link #active} is set.
 */
public final class GBuffer {
    private static @Nullable GBuffer active;

    final int width, height, scale, fbWidth;
    /** Index ({@code row * scale + column} in the framebuffer's orientation) of the centre sample of a block. */
    final int centre;
    /** Order of preference of each sample in a block: nearest the centre first. */
    private final int[] rank;
    /** For each framebuffer column and row: the output pixel's column and row, and the sample's column and row. */
    private final int[] outX, sampleX, outY, sampleY;

    /**
     * Opaque: texture colour times tint (sRGB, alpha unused), normal (packed), lights (packed, with the sample of the
     * block the surface was recorded at in the top byte), Camera Obscura's light.
     */
    final int[] albedo, normal, light;
    final float[] coLight;
    /**
     * Translucent surfaces, in tiles of {@link #TILE} pixels square made where the first one is drawn: water and glass
     * usually cover a small part of the picture, and every pixel's would take 100 MB at 4K.
     */
    private final Translucent[] translucent;
    private final int tilesX;
    private static final int TILE_SHIFT = 6, TILE = 1 << TILE_SHIFT;

    /** Colour with alpha, normal, sky light (as in {@link #sky}), distance from the camera (infinite = none). */
    private static final class Translucent {
        final int[] albedo = new int[TILE * TILE], normal = new int[TILE * TILE];
        final byte[] sky = new byte[TILE * TILE];
        final float[] dist = new float[TILE * TILE];

        Translucent() {
            Arrays.fill(dist, Float.POSITIVE_INFINITY);
        }
    }

    GBuffer(int width, int height, int scale, int fbWidth) {
        this.width = width;
        this.height = height;
        this.scale = scale;
        this.fbWidth = fbWidth;
        int half = scale / 2;
        this.centre = half * scale + half;
        rank = new int[scale * scale];
        for (int i = 0; i < rank.length; i++) {
            int dx = i % scale - half, dy = i / scale - half;
            rank[i] = (dx * dx + dy * dy) * rank.length + i;
        }
        outX = new int[fbWidth];
        sampleX = new int[fbWidth];
        for (int fx = 0; fx < fbWidth; fx++) {
            outX[fx] = fx / scale;
            sampleX[fx] = fx % scale;
        }
        outY = new int[height * scale];
        sampleY = new int[height * scale];
        for (int fy = 0; fy < outY.length; fy++) {
            outY[fy] = height - 1 - fy / scale;
            sampleY[fy] = (fy % scale) * scale;
        }
        int n = width * height;
        albedo = new int[n];
        normal = new int[n];
        light = new int[n];
        coLight = new float[n];
        tilesX = (width + TILE - 1) >> TILE_SHIFT;
        translucent = new Translucent[tilesX * ((height + TILE - 1) >> TILE_SHIFT)];
        Arrays.fill(coLight, -1); // -1 = no opaque surface
    }

    public static @Nullable GBuffer active() {
        return RenderFlags.rendering() ? active : null;
    }

    void activate() {
        active = this;
    }

    static void deactivate() {
        active = null;
    }

    boolean hasOpaque(int i) {
        return coLight[i] >= 0;
    }

    private @Nullable Translucent tile(int x, int y) {
        return translucent[(y >> TILE_SHIFT) * tilesX + (x >> TILE_SHIFT)];
    }

    private static int inTile(int x, int y) {
        return (y & (TILE - 1)) << TILE_SHIFT | (x & (TILE - 1));
    }

    /** The distance to the translucent surface at pixel (x, y), infinite where there is none. */
    float tDist(int x, int y) {
        Translucent t = tile(x, y);
        return t == null ? Float.POSITIVE_INFINITY : t.dist[inTile(x, y)];
    }

    /** These three only where {@link #tDist} is finite. */
    int tAlbedo(int x, int y) {
        return tile(x, y).albedo[inTile(x, y)];
    }

    int tNormal(int x, int y) {
        return tile(x, y).normal[inTile(x, y)];
    }

    int tSky(int x, int y) {
        return tile(x, y).sky[inTile(x, y)];
    }

    /** Which sample of the block the opaque surface was recorded at. */
    int opaqueSample(int i) {
        return light[i] >>> 24;
    }

    /**
     * Called for every fragment that passed the depth test, with the colour Camera Obscura's terrain shader
     * returned for it. (fx, fy) is its place in the framebuffer (rows bottom-up).
     */
    public void record(int fx, int fy, FragmentIn in, Uniforms uniforms, int src) {
        if (fy >= outY.length) return;
        int ox = outX[fx], oy = outY[fy];
        if (ox >= width) return;
        int i = oy * width + ox;
        int sample = sampleY[fy] + sampleX[fx];

        int alpha = src >>> 24;
        if (alpha == 0) return; // cut-out part of a texture: nothing is drawn
        if (alpha == 255) {
            // A surface at a sample further from the centre than the one already kept doesn't replace it.
            if (hasOpaque(i) && sample != opaqueSample(i) && rank[sample] > rank[opaqueSample(i)]) return;
        } else if (sample != centre) {
            return;
        }

        int tex = in.texel;
        int tint = in.tint;
        int r = ((tex >> 16) & 255) * ARGB.red(tint) / 255;
        int g = ((tex >> 8) & 255) * ARGB.green(tint) / 255;
        int b = (tex & 255) * ARGB.blue(tint) / 255;
        int packedNormal = packNormal(in.normalX, in.normalY, in.normalZ);
        int skyLight = unit8(in.skyLight);
        double dx = in.worldX - uniforms.cameraPos.x, dy = in.worldY - uniforms.cameraPos.y, dz = in.worldZ - uniforms.cameraPos.z;
        float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        Translucent t = tile(ox, oy);
        int ti = inTile(ox, oy);

        if (alpha == 255) {
            albedo[i] = 0xFF000000 | r << 16 | g << 8 | b;
            normal[i] = packedNormal;
            light[i] = skyLight | unit8(in.blockLight) << 8 | unit8(in.ao) << 16 | sample << 24;
            coLight[i] = (float) matteLight(in, uniforms);
            // An opaque surface drawn later in front of a translucent one (entities are drawn late) hides it.
            if (sample == centre && t != null && dist < t.dist[ti]) t.dist[ti] = Float.POSITIVE_INFINITY;
        } else if (dist < (t == null ? Float.POSITIVE_INFINITY : t.dist[ti])) {
            if (t == null) t = translucent[(oy >> TILE_SHIFT) * tilesX + (ox >> TILE_SHIFT)] = new Translucent();
            t.albedo[ti] = alpha << 24 | r << 16 | g << 8 | b;
            t.normal[ti] = packedNormal;
            t.sky[ti] = (byte) skyLight;
            t.dist[ti] = dist;
        }
    }

    /** The light factor Camera Obscura's MatteShader multiplies the texture with (same formula). */
    private static double matteLight(FragmentIn in, Uniforms uniforms) {
        double nx = Math.abs(in.localNormalX), ny = in.localNormalY, nz = Math.abs(in.localNormalZ);
        double faceLight = 0.9f;
        if (in.shade) faceLight = ny > 0.5 ? 0.9f : ny < -0.5 ? 0.6f : nz > nx ? 0.8f : 0.7f;
        double sky = Math.max(uniforms.skyLight * in.skyLight, 0);
        double ambient = Math.max(Math.min(1, in.blockLight + sky), 0.1);
        return Math.max(0, (ambient - Math.min(1, 0.8f - 0.9f * in.ao)) * faceLight);
    }

    private static int unit8(double v) {
        return (int) Math.round(Math.clamp(v, 0, 1) * 255);
    }

    private static int packNormal(double x, double y, double z) {
        double len = Math.sqrt(x * x + y * y + z * z);
        if (len < 1e-9) return packNormal(0, 1, 0);
        return comp(x / len) | comp(y / len) << 10 | comp(z / len) << 20;
    }

    private static int comp(double v) {
        return (int) Math.round((v * 0.5 + 0.5) * 1023);
    }

    /** The values the packed fields stand for, looked up instead of divided (the shader unpacks them often). */
    private static final double[] NORMAL = new double[1024], UNIT = new double[256];
    static {
        for (int i = 0; i < 1024; i++) NORMAL[i] = i / 1023.0 * 2 - 1;
        for (int i = 0; i < 256; i++) UNIT[i] = i / 255.0;
    }

    static double nx(int p) { return NORMAL[p & 1023]; }
    static double ny(int p) { return NORMAL[(p >> 10) & 1023]; }
    static double nz(int p) { return NORMAL[(p >> 20) & 1023]; }
    static double sky(int p) { return UNIT[p & 255]; }
    static double block(int p) { return UNIT[(p >> 8) & 255]; }
    static double ao(int p) { return UNIT[(p >> 16) & 255]; }
}
