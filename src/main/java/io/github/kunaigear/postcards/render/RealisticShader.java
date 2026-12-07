package io.github.kunaigear.postcards.render;

import io.github.kunaigear.postcards.config.PostcardsConfig;
import io.github.kunaigear.postcards.obscura.color.BlockColors;
import io.github.kunaigear.postcards.obscura.renderer.ChunkMeshCache;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4d;
import org.joml.Matrix4dc;
import org.joml.Vector3d;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.function.IntConsumer;

/**
 * The "realistic" shader: relights the frame from the {@link GBuffer} in high dynamic range, in the style of
 * modern shader packs:
 * <ul>
 *   <li>a physically based sky ({@link Atmosphere}) with sun, moon, stars and procedural clouds that change daily,</li>
 *   <li>sunlight coloured by the atmosphere, with soft voxel shadows, cloud shadows and light through leaves,</li>
 *   <li>leaves that glow when backlit, with a sheen and relief up close; plants lit like the ground they grow on,</li>
 *   <li>sky light from the actual sky colour, weakened by screen-space ambient occlusion, warm block light and a
 *   light floor, so nothing is pitch black,</li>
 *   <li>water with sky reflections, sun glints and depth-based absorption,</li>
 *   <li>aerial perspective, automatic exposure, bloom and AgX filmic tone mapping.</li>
 * </ul>
 * Runs on the render thread and yields through {@link Throttle}.
 */
final class RealisticShader {
    private RealisticShader() {}

    private static final int MAX_SHADOW_STEPS = 200;
    /** How strongly the relief of leaf textures bends their normals. */
    private static final double RELIEF = 6;
    /** Reach (blocks) and samples of the screen-space ambient occlusion. */
    private static final double AO_RADIUS = 3.5;
    private static final int AO_SAMPLES = 8;
    /** The exposure is metered on every this many pixels. */
    private static final int METER_STEP = 7;
    /**
     * The sample spiral, with a different rotation for each pixel of a 4x4 tile (the blur averages them): for each
     * rotation and sample, the direction, and each sample's distance as a fraction of the radius.
     */
    private static final double[] AO_SPIRAL_COS = new double[16 * AO_SAMPLES], AO_SPIRAL_SIN = new double[16 * AO_SAMPLES],
            AO_SPIRAL_R = new double[AO_SAMPLES];
    static {
        for (int tile = 0; tile < 16; tile++) {
            double rot = tile * (Math.PI * 2 / 16);
            for (int k = 0; k < AO_SAMPLES; k++) {
                double a = rot + k * 2.399963;
                AO_SPIRAL_COS[tile * AO_SAMPLES + k] = Math.cos(a);
                AO_SPIRAL_SIN[tile * AO_SAMPLES + k] = Math.sin(a);
            }
        }
        for (int k = 0; k < AO_SAMPLES; k++) AO_SPIRAL_R[k] = Math.sqrt((k + 0.5) / AO_SAMPLES);
    }
    /** exp(-x), for the weights of the depth-aware blurs. */
    private static final Curve EXP_NEG = new Curve(8192, 40, x -> Math.exp(-x));
    /** Light that gets through one leaf block. */
    private static final double LEAF_TRANSMITTANCE = 0.5;
    /** The layer of cumulus clouds, in blocks above sea level. */
    private static final double CLOUD_BOTTOM = 900, CLOUD_TOP = 1250;
    private static final double[] TORCH = {1.0, 0.56, 0.26};
    private static final double[] FLOOR_TINT = {0.86, 0.93, 1.1};
    /** How much of the sky's light reaches surfaces in shade. Below 1 for deeper, more contrasty shadows. */
    private static final double SHADE = 0.72;

    /**
     * {@code lod}: distant terrain beyond the render distance (or null), drawn up to {@code lodFar} blocks.
     */
    static void apply(BufferedImage image, SimpleShader.Frame f, GBuffer gb, Level level, PostcardsConfig.RealisticSettings st,
                      @org.jetbrains.annotations.Nullable LodTerrain lod, double lodFar) {
        int w = image.getWidth(), h = image.getHeight(), n = w * h;
        int[] px = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int fbW = f.framebuffer().width, fbH = f.framebuffer().height, scale = f.scale();
        int samples = scale * scale;
        Vector3d cam = f.camera();
        double[] depth = f.framebuffer().getDepthBuffer();
        short[] bgMask = backgroundSamples(depth, w, h, fbW, scale);
        ViewRays rays = new ViewRays(f.inverseViewProjection(), cam);
        PixelRays pixelRays = new PixelRays(rays, gb, w, h, fbW, fbH);
        double renderDistance = f.fogEnd();

        // Sun, moon and weather, from the same values Minecraft uses for its own sky.
        Vec3 camPos = new Vec3(cam.x, cam.y, cam.z);
        var env = level.environmentAttributes();
        double sunAngle = env.getValue(EnvironmentAttributes.SUN_ANGLE, camPos) * Mth.DEG_TO_RAD;
        double moonAngle = env.getValue(EnvironmentAttributes.MOON_ANGLE, camPos) * Mth.DEG_TO_RAD;
        double starBrightness = env.getValue(EnvironmentAttributes.STAR_BRIGHTNESS, camPos);
        int moonPhase = env.getValue(EnvironmentAttributes.MOON_PHASE, camPos).ordinal();
        double moonBrightness = 0.15 + 0.85 * (Math.cos(moonPhase * Math.PI / 4) * 0.5 + 0.5);
        double rain = level.getRainLevel(1), thunder = level.getThunderLevel(1);
        double overcast = Math.clamp(rain * 0.85 + thunder * 0.15, 0, 1);
        Atmosphere atm = new Atmosphere(-Math.sin(sunAngle), Math.cos(sunAngle), 0, -Math.sin(moonAngle), Math.cos(moonAngle), 0,
                moonBrightness, Math.clamp(cam.y - 63, 0, 3000) + 100, overcast);
        long clock = level.getDefaultClockTime(), day = clock / 24000;
        Sky sky = new Sky(atm, cam, st, overcast, starBrightness, day, clock % 24000);
        sky.dimensionLight = level.dimensionType().ambientLight();
        if (!level.dimensionType().hasSkyLight()) {
            // The Nether and the End have no sky to speak of: their background is the dimension's fog colour.
            int fc = f.fogColor();
            sky.flat = new double[]{toLinear(((fc >> 16) & 255) / 255.0) * 0.08, toLinear(((fc >> 8) & 255) / 255.0) * 0.08,
                    toLinear((fc & 255) / 255.0) * 0.08};
        }
        // Where the world fades into the sky: the end of the distant terrain if there is any.
        double fadeEnd = lod != null ? lodFar : renderDistance;
        double lodStart = renderDistance * 0.75;
        LodTerrain.Horizon horizon = lod != null ? lod.horizon(cam.x, cam.y, cam.z, lodStart * 0.7) : null;

        // The light that casts shadows: the sun by day, the moon by night.
        boolean sunLight = atm.sy > 0 || atm.sy > atm.my;
        double lx = sunLight ? atm.sx : atm.mx, ly = sunLight ? atm.sy : atm.my, lz = sunLight ? atm.sz : atm.mz;
        double[] lightIrr = sunLight ? atm.sunIrradiance : atm.moonIrradiance;
        double lightUp = Math.clamp(ly / 0.06, 0, 1);

        int maxY = LoadedChunks.highestBlock(level);
        LightBlockers blockers = new LightBlockers(level);
        blockers.aim(lx, lz, MAX_SHADOW_STEPS, Mth.floor(cam.x) >> 4, Mth.floor(cam.z) >> 4, (int) Math.ceil(renderDistance / 16) + 1);

        // Pass 1: positions and shadows for every opaque pixel.
        float[] dist = new float[n], shadow = new float[n];
        byte[] mat = new byte[n];
        Parallel.rows(h, () -> new IntConsumer() {
            // Not the local: that one is cleared below to free the buffer.
            final double[] depthBuffer = f.framebuffer().getDepthBuffer();
            final ChunkMeshCache.FastBlockGetter blocks = new ChunkMeshCache.FastBlockGetter(level);
            final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            final LightBlockers.View view = blockers.view();
            final double[] ray = new double[3];
            final Vector3d tmp = new Vector3d();
            BlockState lastState = null;
            int lastMat = SOLID;

            @Override
            public void accept(int y) {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    // The sample the G-buffer kept the opaque surface at (the centre one if there is none).
                    int os = gb.hasOpaque(i) ? gb.opaqueSample(i) : gb.centre;
                    int fbX = x * scale + os % scale, fbY = (h - 1 - y) * scale + os / scale;
                    // An opaque surface drawn without depth leaves the background showing there.
                    if (!gb.hasOpaque(i) || (bgMask[i] >> os & 1) != 0) {
                        dist[i] = Float.POSITIVE_INFINITY;
                        continue;
                    }
                    pixelRays.at(x, y, ray);
                    // Through the frame's own matrices: they're in floats, so far from the origin their eye isn't quite cam.
                    tmp.set((fbX + 0.5) / fbW * 2 - 1, (fbY + 0.5) / fbH * 2 - 1, depthBuffer[fbY * fbW + fbX]);
                    f.inverseViewProjection().transformProject(tmp);
                    double ox = tmp.x, oy = tmp.y, oz = tmp.z;
                    dist[i] = (float) Math.sqrt((ox - cam.x) * (ox - cam.x) + (oy - cam.y) * (oy - cam.y) + (oz - cam.z) * (oz - cam.z));
                    int np = gb.normal[i];
                    double nx = GBuffer.nx(np), ny = GBuffer.ny(np), nz = GBuffer.nz(np);
                    if (nx * ray[0] + ny * ray[1] + nz * ray[2] > 0) { nx = -nx; ny = -ny; nz = -nz; }
                    BlockState state = blocks.getBlockState(cursor.set(Mth.floor(ox - nx * 0.02), Mth.floor(oy - ny * 0.02), Mth.floor(oz - nz * 0.02)));
                    int m;
                    if (state.isAir()) {
                        m = leavesAround(view, ox, oy, oz) ? LEAVES : SOLID;
                    } else {
                        if (state != lastState) { lastState = state; lastMat = material(state); }
                        m = lastMat;
                    }
                    mat[i] = (byte) m;
                    if (lightUp <= 0 || GBuffer.sky(gb.light[i]) <= 0.01) continue;
                    double ndl = nx * lx + ny * ly + nz * lz;
                    if (ndl <= 0 && m == SOLID) continue;
                    shadow[i] = (float) transmittanceToLight(view, ox + nx * 0.03, oy + ny * 0.03, oz + nz * 0.03, lx, ly, lz, maxY);
                }
            }
        });

        // The rest needs only the background samples: free the depth buffer, it's large at 4K.
        depth = null;
        f.framebuffer().releaseDepth();

        // Pass 2: soften the shadows (depth-aware blur), so edges look like a real sun's penumbra.
        int radius = (int) Math.round(Math.max(1, w / 1300.0) * st.shadowSoftness);
        if (radius > 0) softenShadows(shadow, dist, w, h, radius);
        Occlusion occlusion = ambientOcclusion(dist, pixelRays, gb, mat, w, h, f.sampleAngle() * scale);

        // Clouds behind everything that isn't solid near terrain, at half resolution (they're soft anyway).
        sky.prepareClouds(rays, w, h, dist, bgMask, fadeEnd * 0.55);
        sky.prepareHaze(rays, w, h);

        // Pass 3: lighting.
        float[] hr = new float[n], hg = new float[n], hb = new float[n];
        // For the exposure, which is metered on every METER_STEP-th pixel.
        boolean[] surface = new boolean[(n + METER_STEP - 1) / METER_STEP];
        float[] meter = new float[surface.length];
        // How much open sky each pixel shows, where the sun's light comes through (for sun rays).
        float[] open = new float[n];
        // The distance to whatever each shaded pixel shows (for reflections).
        float[] shown = new float[n];
        // Angle covered by one supersample, for choosing how detailed distant textures are.
        double sampleAngle = f.sampleAngle();
        Reflections reflections = new Reflections(f, w, h, hr, hg, hb, shown);
        Sky sharedSky = sky;
        class Lighting {
            final double[] c = new double[3], s = new double[3], amb = new double[3], opq = new double[3], haze = new double[3], d = new double[3];
            final double[] scratch = new double[3], sd = new double[3], skyC = new double[3], c2 = new double[3], tint = new double[3], lodAlb = new double[3];
            final double[] surfAlb = new double[3];
            final ChunkMeshCache.FastBlockGetter blocks = new ChunkMeshCache.FastBlockGetter(level);
            final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            final Texels texels = new Texels(blocks, f.sampleAngle() * scale);
            final LodTerrain.Hit lodHit = new LodTerrain.Hit(), shadowHit = new LodTerrain.Hit();
            final Reference2IntOpenHashMap<BlockState> materials = new Reference2IntOpenHashMap<>();
            final Sky sky = sharedSky.fork();
            final Reflections.Tracer ssr;

            Lighting(boolean recording) {
                ssr = reflections.tracer(recording);
            }

            void pixel(int x, int y) {
                ssr.startPixel(y);
                int fbYBase = (h - 1 - y) * scale;
                int i = y * w + x;
                pixelRays.at(x, y, d);

                // Background (sky) samples in this pixel's supersampled block, and the colour behind them.
                int bgBits = bgMask[i], bg = Integer.bitCount(bgBits & 0xFFFF);
                boolean opaque = Float.isFinite(dist[i]);
                boolean translucent = gb.tDist(x, y) < (opaque ? dist[i] : Float.POSITIVE_INFINITY);
                // What's behind the near terrain: distant (LOD) terrain where a ray finds some, otherwise the sky.
                // Traced for every background sample of the supersampled block, so its edges are as smooth as the
                // near terrain's.
                boolean lodBg = false;
                double lodMeter = 0, lodDist = Double.POSITIVE_INFINITY, skyFrac = 0;
                if (bg > 0 || !opaque) {
                    skyFrac = opaque ? bg / (double) samples : 1;
                    if (lod == null) {
                        sky.background(x, y, d[0], d[1], d[2], s);
                    } else {
                        boolean skyDone = false;
                        int traced = 0, hits = 0;
                        double sr = 0, sg = 0, sb = 0, msum = 0, dsum = 0;
                        for (int sy2 = 0; sy2 < scale; sy2++) {
                            for (int sx2 = 0; sx2 < scale; sx2++) {
                                if (bg > 0 && (bgBits >> (sy2 * scale + sx2) & 1) == 0) continue;
                                rays.through((x * scale + sx2 + 0.5) / fbW * 2 - 1, (fbYBase + sy2 + 0.5) / fbH * 2 - 1, sd);
                                traced++;
                                if ((sd[1] <= 0 || cam.y <= lod.maxTop + 1) && !horizon.clear(sd[0], sd[1], sd[2], lodStart)
                                        && lod.trace(cam.x, cam.y, cam.z, sd[0], sd[1], sd[2], lodStart, lodFar, lodHit)) {
                                    msum += shadeLod(x, y, lod, lodHit, shadowHit, sd, cam, atm, sky, st, lx, ly, lz, lightIrr, lightUp,
                                            overcast, fadeEnd, sampleAngle, ssr, amb, haze, scratch, tint, lodAlb, materials, c2);
                                    dsum += lodHit.water ? lodHit.waterT : lodHit.t;
                                    hits++;
                                } else {
                                    if (!skyDone) {
                                        sky.background(x, y, d[0], d[1], d[2], skyC);
                                        skyDone = true;
                                    }
                                    c2[0] = skyC[0]; c2[1] = skyC[1]; c2[2] = skyC[2];
                                }
                                sr += c2[0]; sg += c2[1]; sb += c2[2];
                            }
                        }
                        s[0] = sr / traced; s[1] = sg / traced; s[2] = sb / traced;
                        lodBg = hits * 2 >= traced;
                        lodMeter = hits > 0 ? msum / hits : 0;
                        skyFrac *= (traced - hits) / (double) traced;
                        if (lodBg) lodDist = dsum / hits;
                    }
                    open[i] = (float) (skyFrac * sky.cloudTransmittance(x, y));
                }
                if (!opaque && !translucent) {
                    store(hr, hg, hb, i, s);
                    shown[i] = (float) lodDist;
                    if (lodBg && i % METER_STEP == 0) {
                        surface[i / METER_STEP] = true;
                        meter[i / METER_STEP] = (float) lodMeter;
                    }
                    return;
                }

                // Surface colour. Where Camera Obscura's light is reliable, divide it out of the anti-aliased
                // pixel; otherwise use the recorded centre sample.
                int pc = px[i];
                double pr = ((pc >> 16) & 255) / 255.0, pg = ((pc >> 8) & 255) / 255.0, pb = (pc & 255) / 255.0;
                int fog = f.fogColor();
                if (bg > 0) {
                    double k = 1.0 / (samples - bg);
                    pr = (pr * samples - bg * ((fog >> 16) & 255) / 255.0) * k;
                    pg = (pg * samples - bg * ((fog >> 8) & 255) / 255.0) * k;
                    pb = (pb * samples - bg * (fog & 255) / 255.0) * k;
                }

                // Water in front of the opaque surface (or of the background).
                double td = gb.tDist(x, y);
                double wx = cam.x + d[0] * td, wy = cam.y + d[1] * td, wz = cam.z + d[2] * td;
                int tnp = translucent ? gb.tNormal(x, y) : 0;
                double tnx = GBuffer.nx(tnp), tny = GBuffer.ny(tnp), tnz = GBuffer.nz(tnp);
                boolean water = translucent && blocks.getBlockState(cursor.set(Mth.floor(wx - tnx * 0.02), Mth.floor(wy - tny * 0.02),
                        Mth.floor(wz - tnz * 0.02))).getFluidState().is(FluidTags.WATER);

                double surfDist;
                if (opaque) {
                    double lco = gb.coLight[i];
                    int alb = gb.albedo[i];
                    if (lco > 0.12 && !translucent) {
                        surfAlb[0] = toLinear(Math.clamp(pr / lco, 0, 1));
                        surfAlb[1] = toLinear(Math.clamp(pg / lco, 0, 1));
                        surfAlb[2] = toLinear(Math.clamp(pb / lco, 0, 1));
                    } else {
                        surfAlb[0] = LINEAR_8[(alb >> 16) & 255]; surfAlb[1] = LINEAR_8[(alb >> 8) & 255]; surfAlb[2] = LINEAR_8[alb & 255];
                    }
                    double ox = cam.x + d[0] * dist[i], oy = cam.y + d[1] * dist[i], oz = cam.z + d[2] * dist[i];
                    double cavity = 1;
                    if ((texels.footprint(gb.normal[i], d, dist[i]) > 1 || mat[i] == LEAVES) && texels.locate(ox, oy, oz)) {
                        texels.filter(surfAlb);
                        if (mat[i] == LEAVES) cavity = texels.relief();
                    }
                    // The gaps between leaves are shaded by the leaves around them.
                    double sun = shadow[i] * (0.7 + 0.3 * cavity);
                    if (water && sun > 0) sun *= caustics(ox, oz, wy - oy, lx, ly, lz);
                    shadeOpaque(gb, i, mat[i], texels.normal, Math.min(occlusion.at(x, y, dist[i]), 0.5 + 0.5 * cavity), d, ox, oy, oz, surfAlb[0], surfAlb[1],
                            surfAlb[2], sun, atm, sky, st, blocks, cursor, lx, ly, lz, lightIrr, lightUp, translucent, amb, opq);
                    surfDist = dist[i];
                } else {
                    // Glass or water with nothing near behind it: it's in front of the background.
                    opq[0] = s[0]; opq[1] = s[1]; opq[2] = s[2];
                    surfDist = gb.tDist(x, y);
                }

                if (translucent) {
                    if (water) {
                        shadeWater(gb.tAlbedo(x, y), GBuffer.sky(gb.tSky(x, y)), d, td, wx, wy, wz, tnx, tny, tnz,
                                opaque ? dist[i] - td : Double.POSITIVE_INFINITY, opq, atm, sky, st, ssr, c);
                    } else {
                        shadeGlass(gb, x, y, opq, atm, c);
                    }
                    surfDist = td;
                } else {
                    c[0] = opq[0]; c[1] = opq[1]; c[2] = opq[2];
                }

                if (i % METER_STEP == 0) meter[i / METER_STEP] = (float) (0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]);
                applyHaze(x, y, c, d, surfDist, cam, sky, st, overcast, fadeEnd, haze);

                // Background samples without a surface. Camera Obscura doesn't write depth for translucent surfaces,
                // so where there is only glass or water, its background samples are still covered by it.
                double cover = opaque ? bg / (double) samples : 0;
                for (int k = 0; k < 3; k++) c[k] += (s[k] - c[k]) * cover;
                store(hr, hg, hb, i, c);
                shown[i] = (float) (cover < 0.5 ? surfDist : lodDist);
                if (i % METER_STEP == 0) surface[i / METER_STEP] = cover < 0.5 || lodBg;
            }
        }
        // Reflections show other pixels, so they're traced once every pixel is shaded: until then, only note which
        // pixels show one. Those whose reflection shows another of them go last, top to bottom, as they'd have been
        // shaded one row after another.
        Parallel.rows(h, () -> {
            Lighting l = new Lighting(true);
            return y -> {
                for (int x = 0; x < w; x++) {
                    l.pixel(x, y);
                    if (l.ssr.traced) reflections.state[y * w + x] = Reflections.REFLECTS;
                }
            };
        });
        reflections.index();
        Parallel.rows(h, () -> {
            Lighting l = new Lighting(false);
            return y -> {
                for (int x = 0; x < w; x++) {
                    if (reflections.state[y * w + x] == 0) continue;
                    l.pixel(x, y);
                    if (l.ssr.waits) reflections.state[y * w + x] = Reflections.WAITS;
                }
            };
        });
        Lighting last = new Lighting(false);
        for (int y = 0; y < h; y++) {
            Throttle.checkpoint();
            for (int x = 0; x < w; x++) {
                if (reflections.state[y * w + x] == Reflections.WAITS) last.pixel(x, y);
            }
        }

        if (st.sunRays > 0 && lightUp > 0 && sky.flat == null) {
            sunRays(hr, hg, hb, open, pixelRays, w, h, f, lx, ly, lz, lightIrr, overcast, st);
        }
        finish(px, hr, hg, hb, surface, meter, w, h, st);
    }

    /**
     * Sun rays: sunlight scattered towards the camera by the haze, except where trees, terrain or clouds shade the
     * air in between. Done in screen space, as a blur of the open sky towards the sun (as in GPU Gems 3), so the sun
     * has to be in front of the camera.
     */
    private static void sunRays(float[] r, float[] g, float[] b, float[] open, PixelRays pixelRays,
                                int w, int h, SimpleShader.Frame f, double lx, double ly, double lz, double[] lightIrr,
                                double overcast, PostcardsConfig.RealisticSettings st) {
        Vector3d cam = f.camera();
        Matrix4d viewProjection = new Matrix4d(f.inverseViewProjection()).invert();
        Vector3d forward = f.inverseViewProjection().transformProject(new Vector3d(0, 0, 1)).sub(cam).normalize();
        if (forward.x * lx + forward.y * ly + forward.z * lz < 0.05) return;
        Vector3d p = viewProjection.transformProject(new Vector3d(cam.x + lx * 1e4, cam.y + ly * 1e4, cam.z + lz * 1e4));
        double sunX = (p.x + 1) * 0.5 * w, sunY = h - (p.y + 1) * 0.5 * h;
        // Fades out as the sun moves far off the picture.
        double off = Math.max(Math.max(-sunX, sunX - w) / w, Math.max(-sunY, sunY - h) / h);
        double visible = 1 - smoothstep(0, 0.7, off);
        if (visible <= 0) return;

        int q = 4, bw = Math.max(1, w / q), bh = Math.max(1, h / q);
        float[] mask = new float[bw * bh], rays = new float[bw * bh];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) mask[Math.min(bh - 1, y / q) * bw + Math.min(bw - 1, x / q)] += open[y * w + x];
        }
        for (int i = 0; i < mask.length; i++) mask[i] /= q * q;
        int samples = 40;
        double decay = 0.965, sx = sunX / q - 0.5, sy = sunY / q - 0.5;
        Parallel.rows(bh, () -> y -> {
            for (int x = 0; x < bw; x++) {
                double stepX = (sx - x) / samples * 0.95, stepY = (sy - y) / samples * 0.95;
                double px = x, py = y, sum = 0, wt = 1, wsum = 0;
                for (int k = 0; k < samples; k++) {
                    px += stepX; py += stepY;
                    int ix = (int) Math.round(px), iy = (int) Math.round(py);
                    if (ix >= 0 && iy >= 0 && ix < bw && iy < bh) sum += mask[iy * bw + ix] * wt;
                    else sum += wt; // beyond the picture's edge, assume open sky
                    wsum += wt;
                    wt *= decay;
                }
                rays[y * bw + x] = (float) (sum / wsum);
            }
        });
        // Stronger with a low sun (a longer path through the haze) and in hazy weather.
        double k = 0.016 * st.sunRays * st.haze * (1 + 1.5 * overcast) * (1 + 2 * (1 - smoothstep(0.05, 0.4, ly))) * visible;
        Parallel.rows(h, () -> {
            double[] d = new double[3];
            return y -> {
                double fy = Math.clamp((y + 0.5) / q - 0.5, 0, bh - 1);
                int y0 = (int) fy, y1 = Math.min(bh - 1, y0 + 1);
                double ty = fy - y0;
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    double fx = Math.clamp((x + 0.5) / q - 0.5, 0, bw - 1);
                    int x0 = (int) fx, x1 = Math.min(bw - 1, x0 + 1);
                    double tx = fx - x0;
                    double ray = (rays[y0 * bw + x0] * (1 - tx) + rays[y0 * bw + x1] * tx) * (1 - ty)
                            + (rays[y1 * bw + x0] * (1 - tx) + rays[y1 * bw + x1] * tx) * ty;
                    pixelRays.at(x, y, d);
                    double mu = d[0] * lx + d[1] * ly + d[2] * lz;
                    double phase = Sky.hg(mu, 0.72);
                    // The open sky already has its glow around the sun.
                    double a = ray * phase * k * (1 - 0.6 * open[i]);
                    r[i] += (float) (lightIrr[0] * a); g[i] += (float) (lightIrr[1] * a); b[i] += (float) (lightIrr[2] * a);
                }
            };
        });
    }

    /**
     * Aerial perspective: distant surfaces fade into the light of the atmosphere in front of them, and near
     * {@code fadeEnd} (the end of what's loaded) into the sky behind pixel (x, y), clouds included.
     */
    private static void applyHaze(int x, int y, double[] c, double[] d, double surfDist, Vector3d cam, Sky sky,
                                  PostcardsConfig.RealisticSettings st, double overcast, double fadeEnd, double[] haze) {
        double py = cam.y + d[1] * surfDist;
        double height = EXP_NEG.at(Math.max(0, (py + cam.y) * 0.5 - 64) / 140);
        double density = st.haze / 2200.0 * (1 + 3 * overcast) * height;
        double fogAmt = 1 - EXP_NEG.at(surfDist * density);
        sky.haze(x, y, haze);
        for (int k = 0; k < 3; k++) c[k] += (haze[k] - c[k]) * fogAmt;
        double border = smoothstep(fadeEnd * 0.55, fadeEnd * 0.99, surfDist);
        if (border > 0) {
            sky.background(x, y, d[0], d[1], d[2], haze);
            for (int k = 0; k < 3; k++) c[k] += (haze[k] - c[k]) * border;
        }
    }

    /**
     * Distant (LOD) terrain: the hit block's baked texture (biome-tinted, detail chosen by distance), its saved sky
     * and block light, corner shading, shadows traced through the distant blocks, and water over the ground beneath
     * it. Lit by {@link #lightSurface}, exactly like the near terrain. Writes the hazed radiance to {@code out} and
     * returns the brightness before haze (for metering).
     */
    private static double shadeLod(int x, int y, LodTerrain lod, LodTerrain.Hit hit, LodTerrain.Hit shadowHit, double[] d, Vector3d cam,
                                   Atmosphere atm, Sky sky, PostcardsConfig.RealisticSettings st, double lx, double ly,
                                   double lz, double[] lightIrr, double lightUp, double overcast, double fadeEnd,
                                   double sampleAngle, Reflections.Tracer ssr, double[] amb, double[] haze, double[] behind,
                                   double[] tint, double[] alb, Reference2IntOpenHashMap<BlockState> materials, double[] out) {
        double t = hit.t;
        behind[0] = behind[1] = behind[2] = 0;
        if (!hit.deep) {
            double px = cam.x + d[0] * t, py = cam.y + d[1] * t, pz = cam.z + d[2] * t;
            net.minecraft.world.level.biome.Biome biome = lod.biomeAt(hit.x, hit.y, hit.z);
            int tc = biome != null ? LodBlocks.tintColor(hit.baked, biome, hit.x, hit.z) : 0xFFFFFF;
            tint[0] = LINEAR_8[(tc >> 16) & 255]; tint[1] = LINEAR_8[(tc >> 8) & 255]; tint[2] = LINEAR_8[tc & 255];
            double cosI = Math.max(0.15, Math.abs(d[0] * hit.nx + d[1] * hit.ny + d[2] * hit.nz));
            double mip = Math.log(Math.max(1e-6, t * sampleAngle * LodBlocks.RES / cosI)) / Math.log(2);
            LodBlocks.sample(hit.baked, hit.face, hit.a, hit.b, mip, tint, alb);
            int skyL = lod.skyAt(hit.fx, hit.fy, hit.fz), blockL = lod.blockLightAt(hit.fx, hit.fy, hit.fz);
            double ao = lod.ambientOcclusion(hit);
            int material = materials.computeIfAbsent(hit.state, RealisticShader::material);
            double ndl = hit.nx * lx + hit.ny * ly + hit.nz * lz;
            double shadow = 0;
            if (lightUp > 0 && skyL > 0 && (ndl > 0 || material != SOLID)) {
                boolean blocked = lod.trace(px + hit.nx * 0.01, py + hit.ny * 0.01, pz + hit.nz * 0.01, lx, ly, lz, 0.01, 400, shadowHit);
                shadow = blocked && !shadowHit.deep ? 0 : 1;
            }
            lightSurface(d, hit.nx, hit.ny, hit.nz, alb[0], alb[1], alb[2], skyL / 15.0, LIGHT_15.skyVis[skyL], LIGHT_15.torch[blockL], ao, shadow, material,
                    hit.state.getLightEmission() / 15.0, hit.water, px, py, pz, atm, sky, st, lightIrr, lx, ly, lz, lightUp, amb, behind);
        }
        double dist = t;
        if (hit.water) {
            double wt = hit.waterT;
            double wx = cam.x + d[0] * wt, wy = cam.y + d[1] * wt, wz = cam.z + d[2] * wt;
            net.minecraft.world.level.biome.Biome biome = lod.biomeAt(hit.waterX, hit.waterY, hit.waterZ);
            int wc = biome != null ? biome.getWaterColor() : 0x3F76E4;
            // Water as Camera Obscura draws it up close: the water texture (about 0.75 grey) times the biome colour.
            int r = (int) (((wc >> 16) & 255) * 0.75), g = (int) (((wc >> 8) & 255) * 0.75), b = (int) ((wc & 255) * 0.75);
            double skyW = lod.skyAt(hit.waterX, hit.waterY + 1, hit.waterZ) / 15.0;
            shadeWater(0xB0000000 | r << 16 | g << 8 | b, skyW, d, wt, wx, wy, wz, 0, 1, 0,
                    hit.deep ? Double.POSITIVE_INFINITY : t - wt, behind, atm, sky, st, ssr, out);
            dist = wt;
        } else {
            out[0] = behind[0]; out[1] = behind[1]; out[2] = behind[2];
        }
        double lum = 0.2126 * out[0] + 0.7152 * out[1] + 0.0722 * out[2];
        applyHaze(x, y, out, d, dist, cam, sky, st, overcast, fadeEnd, haze);
        return lum;
    }

    /** Direct light, sky light, block light and a light floor on an opaque surface ({@code n}: facing the camera). */
    private static void shadeOpaque(GBuffer gb, int i, int material, double[] n, double occlusion, double[] d, double ox, double oy, double oz,
                                    double ar, double ag, double ab, double shadow, Atmosphere atm, Sky sky,
                                    PostcardsConfig.RealisticSettings st, ChunkMeshCache.FastBlockGetter blocks,
                                    BlockPos.MutableBlockPos cursor, double lx, double ly, double lz, double[] lightIrr,
                                    double lightUp, boolean covered, double[] amb, double[] out) {
        int lp = gb.light[i];
        double nx = n[0], ny = n[1], nz = n[2];
        // Minecraft's corner shading and the screen-space occlusion both darken corners: keep the darker, not both.
        double ao = Math.min(GBuffer.ao(lp), occlusion);
        BlockState state = blocks.getBlockState(cursor.set(Mth.floor(ox - nx * 0.02), Mth.floor(oy - ny * 0.02), Mth.floor(oz - nz * 0.02)));
        lightSurface(d, nx, ny, nz, ar, ag, ab, GBuffer.sky(lp), LIGHT_255.skyVis[lp & 255], LIGHT_255.torch[(lp >> 8) & 255], ao, shadow,
                material, state.getLightEmission() / 15.0,
                covered, ox, oy, oz, atm, sky, st, lightIrr, lx, ly, lz, lightUp, amb, out);
    }

    /**
     * The lighting shared by near and distant terrain: sky light from the sky's colour (weakened in shade and in
     * corners), sunlight or moonlight with shadows (and through leaves), warm block light, a light floor, and glow
     * for light sources. Albedo is linear; {@code ao} is 0-1 corner brightness; {@code skyVis} and {@code torch}
     * from {@link Light}.
     */
    private static void lightSurface(double[] d, double nx, double ny, double nz, double ar, double ag, double ab,
                                     double skyL, double skyVis, double torch, double aoRaw, double shadow, int material,
                                     double emission, boolean covered, double ox, double oy, double oz, Atmosphere atm,
                                     Sky sky, PostcardsConfig.RealisticSettings st, double[] lightIrr, double lx,
                                     double ly, double lz, double lightUp, double[] amb, double[] out) {
        // Grass and flowers are crossed quads facing every way: light them like the ground they grow on.
        if (material == PLANT) { nx = 0; ny = 1; nz = 0; }
        double ao = Math.pow(Math.clamp(aoRaw, 0, 1), 2.0);
        atm.ambient(nx, ny, nz, amb);
        double ndl = nx * lx + ny * ly + nz * lz;
        double lit = lightUp * (skyL > 0.01 ? sky.cloudShadow(ox, oy, oz) : 0), sun = shadow * lit;
        // A leaf block is a cloud of small leaves facing every way, so it's lit from any side the light reaches it.
        double diffuse = material == LEAVES ? 0.3 + 0.7 * Math.max(0, ndl) : Math.max(0, ndl);
        double direct = diffuse * sun;
        // Light coming through leaves and blades towards the eye: mostly forward, so strongest looking into the sun.
        double through = 0, sheen = 0;
        if (material != SOLID && sun > 0) {
            double mu = d[0] * lx + d[1] * ly + d[2] * lz;
            through = lit * (material == LEAVES ? 0.4 : 0.15) * (0.3 + 0.7 * Math.max(0, -ndl)) * Sky.hg(mu, 0.4);
            if (material == LEAVES && ndl > 0) {
                // Seen edge-on, the leaves in front hide each other's highlights.
                double ndv = -(nx * d[0] + ny * d[1] + nz * d[2]);
                sheen = sun * 0.12 * smoothstep(0.1, 0.5, ndv) * ggx(d, nx, ny, nz, lx, ly, lz, 0.45, 0.04);
            }
        }
        double lum = Math.max(1e-4, 0.2126 * ar + 0.7152 * ag + 0.0722 * ab);
        double floor = Math.PI * (st.minLight + 0.1 * sky.dimensionLight);
        // Light sources glow (and bloom), less so seen through water or glass.
        double glow = emission > 0 ? (covered ? 0.15 : 0.7) * emission * emission : 0;

        double[] alb = {ar, ag, ab};
        for (int k = 0; k < 3; k++) {
            // What comes through leaves has been coloured by them on the way: more saturated than what they reflect,
            // and the colour they let through (green) gets deeper into a canopy than the light that reaches it directly.
            double tint = Math.min(2, Math.sqrt(alb[k] / lum));
            double e = amb[k] * skyVis * ao + lightIrr[k] * (direct + (through > 0 ? through * tint * Math.pow(shadow, 1 - 0.6 * Math.min(1, tint)) : 0))
                    + TORCH[k] * torch * ao + FLOOR_TINT[k] * floor * ao;
            out[k] = alb[k] / Math.PI * e + alb[k] * glow + lightIrr[k] * sheen;
        }
    }

    /** GGX specular reflection (Smith visibility, Schlick Fresnel) of a light, times n·l. */
    private static double ggx(double[] d, double nx, double ny, double nz, double lx, double ly, double lz,
                              double roughness, double f0) {
        double hx = lx - d[0], hy = ly - d[1], hz = lz - d[2], hl = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (hl < 1e-6) return 0;
        hx /= hl; hy /= hl; hz /= hl;
        double ndl = Math.max(0, nx * lx + ny * ly + nz * lz), ndv = Math.max(1e-3, -(nx * d[0] + ny * d[1] + nz * d[2]));
        double ndh = Math.max(0, nx * hx + ny * hy + nz * hz), vdh = Math.max(0, lx * hx + ly * hy + lz * hz);
        double a2 = roughness * roughness * roughness * roughness;
        double q = ndh * ndh * (a2 - 1) + 1;
        double dist = a2 / (Math.PI * q * q);
        double vis = 0.5 / (ndl * Math.sqrt(ndv * ndv * (1 - a2) + a2) + ndv * Math.sqrt(ndl * ndl * (1 - a2) + a2) + 1e-6);
        double fresnel = f0 + (1 - f0) * Math.pow(1 - vdh, 5);
        return dist * vis * fresnel * ndl;
    }

    /**
     * Reflections (Fresnel) of the terrain on screen and of the sky, and light absorbed by the water body.
     * {@code tintArgb}: the water's colour as drawn (texture and biome tint); {@code skyLight}: 0-1 at the surface.
     */
    private static void shadeWater(int tintArgb, double skyLight, double[] d, double viewDist, double wx, double wy, double wz,
                                   double nx, double ny, double nz, double depthBelow, double[] behind, Atmosphere atm, Sky sky,
                                   PostcardsConfig.RealisticSettings st, Reflections.Tracer ssr, double[] out) {
        if (ny > 0.5) {
            // Gentle waves. Further away they average out, and the water turns into a calmer mirror.
            double e = 0.04, calm = 1 / (1 + viewDist / 70);
            double h0 = waveHeight(wx, wz);
            nx = -(waveHeight(wx + e, wz) - h0) / e * calm; nz = -(waveHeight(wx, wz + e) - h0) / e * calm; ny = 1;
            double l = Math.sqrt(nx * nx + ny * ny + nz * nz);
            nx /= l; ny /= l; nz /= l;
        }
        double cosV = Math.max(0.02, -(d[0] * nx + d[1] * ny + d[2] * nz));
        double fresnel = (0.02 + 0.98 * Math.pow(1 - cosV, 5)) * st.waterReflections;
        double dn = d[0] * nx + d[1] * ny + d[2] * nz;
        double rx = d[0] - 2 * dn * nx, ry = Math.max(0.02, d[1] - 2 * dn * ny), rz = d[2] - 2 * dn * nz;
        double rl = Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx /= rl; ry /= rl; rz /= rl;
        double[] refl = new double[3], scene = new double[3];
        double skyVis = Math.pow(skyLight, 2);
        // What the reflected ray hits on screen (trees, hills, distant terrain), where it finds something.
        double hit = fresnel > 0.003 ? ssr.trace(wx, wy, wz, rx, ry, rz, scene) : 0;
        // The sky only shows in the reflection where that found nothing (its clouds are slow to compute).
        if (hit < 1) sky.radiance(rx, ry, rz, true, refl);
        double[] up = new double[3];
        atm.ambient(0, 1, 0, up);

        int ta = tintArgb;
        double tr = LINEAR_8[(ta >> 16) & 255], tg = LINEAR_8[(ta >> 8) & 255], tb = LINEAR_8[ta & 255];
        double sunUp = Math.max(0, atm.sy), moonUp = Math.max(0, atm.my);
        double[] scatter = new double[3], tint = {tr, tg, tb};
        for (int k = 0; k < 3; k++) {
            double e = up[k] * skyVis + atm.sunIrradiance[k] * sunUp * 0.5 + atm.moonIrradiance[k] * moonUp * 0.5;
            scatter[k] = tint[k] * (0.22 * e / Math.PI + 0.04 * st.minLight);
        }
        double[] absorb = {0.55, 0.12, 0.08};
        for (int k = 0; k < 3; k++) {
            // Light reaching the bottom crosses the water twice: down from the surface and back up to the eye.
            double t = Double.isFinite(depthBelow) ? Math.exp(-absorb[k] * 2 * Math.max(0, depthBelow)) : 0;
            double body = behind[k] * t + scatter[k] * (1 - t);
            double skyRefl = refl[k] * (fresnel * skyVis + (1 - skyVis) * 0.02 * fresnel);
            out[k] = body * (1 - fresnel) + skyRefl + (scene[k] * fresnel - skyRefl) * hit;
        }
    }

    /** Glass, ice and other translucent blocks: lit with the sky light only, blended over what's behind. */
    private static void shadeGlass(GBuffer gb, int x, int y, double[] behind, Atmosphere atm, double[] out) {
        int ta = gb.tAlbedo(x, y);
        double a = (ta >>> 24) / 255.0;
        int np = gb.tNormal(x, y);
        double[] amb = new double[3];
        atm.ambient(GBuffer.nx(np), GBuffer.ny(np), GBuffer.nz(np), amb);
        double skyVis = Math.pow(GBuffer.sky(gb.tSky(x, y)), 2);
        double[] alb = {LINEAR_8[(ta >> 16) & 255], LINEAR_8[(ta >> 8) & 255], LINEAR_8[ta & 255]};
        for (int k = 0; k < 3; k++) {
            double lit = alb[k] / Math.PI * (amb[k] * skyVis + atm.sunIrradiance[k] * Math.max(0, atm.sy) * skyVis);
            out[k] = behind[k] * (1 - a) + lit * a;
        }
    }

    /** Directional swells (direction x, z, wave number, height) of {@link #waveHeight}. */
    private static final double[][] WAVES = {
            {0.80, 0.60, 0.85, 0.040}, {-0.38, 0.92, 1.55, 0.024}, {0.97, -0.26, 2.70, 0.013}, {-0.71, -0.70, 4.40, 0.007}};

    /** Height of the water surface above its block level, in blocks: a few swells and fine ripples. */
    static double waveHeight(double x, double z) {
        double v = 0;
        for (double[] wv : WAVES) v += Math.sin((wv[0] * x + wv[1] * z) * wv[2] + wv[2] * 7.3) * wv[3];
        return v + (Noise.fbm(x * 1.7, z * 1.7, 3) - 0.5) * 0.05;
    }

    /**
     * Sunlight focused by the waves onto the ground under water: a network of bright lines, which blurs out with
     * depth. {@code depth}: water above the point. 1 = no change; averages to about 1.
     */
    static double caustics(double x, double z, double depth, double lx, double ly, double lz) {
        if (depth <= 0.05) return 1;
        // Where the light passed through the surface above this point.
        double k = depth / Math.max(0.2, ly);
        double px = (x + lx * k) * 0.42, pz = (z + lz * k) * 0.42;
        double a = 1 - Math.abs(Noise.value(px, pz) * 2 - 1), b = 1 - Math.abs(Noise.value(px * 1.37 + 5.2, pz * 1.37 - 3.1) * 2 - 1);
        double lines = Math.pow(a, 7) + Math.pow(b, 7);
        double strength = smoothstep(0.05, 1.2, depth) * Math.exp(-depth * 0.12);
        return Math.max(0, 1 + strength * (lines * 2.6 - 0.55));
    }

    /**
     * The block face texel each pixel shows, from the {@link LodBlocks} pictures, for two things Camera Obscura
     * doesn't do. Textures without flicker in the distance: it samples textures without mipmaps, so where a pixel
     * covers several texels it shows one of them more or less at random, and distant leaves and grass sparkle. There,
     * the albedo is blended towards the face's averaged texture, tinted with the biome colour Camera Obscura uses for
     * that block. And relief on leaves up close ({@link LodBlocks#relief}).
     */
    static final class Texels {
        private final ChunkMeshCache.FastBlockGetter blocks;
        private final double pixelAngle;
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private final double[] white = {1, 1, 1}, tint = new double[3], avg = new double[3];
        private BlockState tintState;
        private long tintPos = Long.MIN_VALUE;
        /** The surface's normal, facing the camera, and how many texels one pixel covers. */
        final double[] normal = new double[3];
        double footprint;
        private BlockState state;
        private LodBlocks.Baked baked;
        private int face;
        private double a, b;

        Texels(ChunkMeshCache.FastBlockGetter blocks, double pixelAngle) {
            this.blocks = blocks;
            this.pixelAngle = pixelAngle;
        }

        /** Sets {@link #normal} and returns {@link #footprint}. */
        double footprint(int packedNormal, double[] d, double dist) {
            double nx = GBuffer.nx(packedNormal), ny = GBuffer.ny(packedNormal), nz = GBuffer.nz(packedNormal);
            if (nx * d[0] + ny * d[1] + nz * d[2] > 0) { nx = -nx; ny = -ny; nz = -nz; } // two-sided plants
            normal[0] = nx; normal[1] = ny; normal[2] = nz;
            double cos = Math.max(0.15, -(nx * d[0] + ny * d[1] + nz * d[2]));
            return footprint = dist * pixelAngle * LodBlocks.RES / cos;
        }

        /** Finds the face and the spot on it after {@link #footprint}; false where there's no block (entities). */
        boolean locate(double ox, double oy, double oz) {
            double nx = normal[0], ny = normal[1], nz = normal[2];
            pos.set(Mth.floor(ox - nx * 0.02), Mth.floor(oy - ny * 0.02), Mth.floor(oz - nz * 0.02));
            state = blocks.getBlockState(pos);
            baked = LodBlocks.get(state, blocks);
            if (baked.empty) return false;
            double fx = Math.clamp(ox - pos.getX(), 0, 1), fy = Math.clamp(oy - pos.getY(), 0, 1), fz = Math.clamp(oz - pos.getZ(), 0, 1);
            double ax = Math.abs(nx), ay = Math.abs(ny), az = Math.abs(nz);
            if (ax >= ay && ax >= az) { face = nx > 0 ? 0 : 1; a = fz; b = fy; }
            else if (ay >= az) { face = ny > 0 ? 2 : 3; a = fx; b = fz; }
            else { face = nz > 0 ? 4 : 5; a = fx; b = fy; }
            return true;
        }

        /** {@code alb}: the surface's linear albedo, blended in place where the pixel covers several texels. */
        void filter(double[] alb) {
            double k = smoothstep(1, 2, footprint);
            if (k <= 0) return;
            if (baked.tint != LodBlocks.Tint.NONE && (state != tintState || pos.asLong() != tintPos)) {
                tintState = state;
                tintPos = pos.asLong();
                ChunkAccess chunk = blocks.getChunkAt(pos);
                int tc = chunk != null ? BlockColors.get(chunk, state, pos) : -1;
                tint[0] = LINEAR_8[(tc >> 16) & 255]; tint[1] = LINEAR_8[(tc >> 8) & 255]; tint[2] = LINEAR_8[tc & 255];
            }
            LodBlocks.sample(baked, face, a, b, Math.log(footprint) / Math.log(2), baked.tint == LodBlocks.Tint.NONE ? white : tint, avg);
            if (avg[0] + avg[1] + avg[2] <= 0) return;
            for (int c = 0; c < 3; c++) alb[c] += (avg[c] - alb[c]) * k;
        }

        /**
         * Bends {@link #normal} by the slope of the leaf texel's relief, and returns how far out of the gaps the
         * texel lies (1 = on top). Fades out where a pixel covers more than about a texel, where it would only add
         * noise.
         */
        double relief() {
            float[] r = baked.relief[face];
            double fade = 1 - smoothstep(0.6, 1.5, footprint);
            if (r == null || fade <= 0) return 1;
            int t = (Math.min(LodBlocks.RES - 1, (int) (b * LodBlocks.RES)) * LodBlocks.RES + Math.min(LodBlocks.RES - 1, (int) (a * LodBlocks.RES))) * 3;
            double sa = r[t] * RELIEF * fade, sb = r[t + 1] * RELIEF * fade;
            // The picture's axes: X faces show (z, y), Y faces (x, z), Z faces (x, y).
            int axisA = face < 2 ? 2 : 0, axisB = face >= 2 && face < 4 ? 2 : 1;
            normal[axisA] -= sa;
            normal[axisB] -= sb;
            double l = Math.sqrt(normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2]);
            normal[0] /= l; normal[1] /= l; normal[2] /= l;
            return 1 - fade * (1 - Math.clamp(r[t + 2] * 1.2, 0, 1));
        }
    }

    /**
     * Screen-space reflections: follows a reflected ray through the picture and returns what it runs into, from the
     * pixels already shaded (the rows above the pixel's own; reflections on water mostly look upwards on screen).
     */
    static final class Reflections {
        /** {@link #state}: the pixel's shading traced a reflection; that reflection showed another such pixel. */
        static final byte REFLECTS = 1, WAITS = 2;
        private static final int STEPS = 64;
        private final Matrix4d viewProjection;
        private final Vector3d cam;
        private final float[] r, g, b, dist;
        private final int w, h;
        private final double fx, fy, fz;
        /** Per pixel: 0, {@link #REFLECTS} or {@link #WAITS}. */
        final byte[] state;
        /**
         * Per row and column of tiles of TILE x TILE pixels: the nearest distance in the tile from its first row to
         * this one. A step nearer than that is in front of every surface there, which is found without reading the
         * large dist array.
         */
        private static final int TILE = 16;
        private final int tilesX;
        private float[] nearest;

        Reflections(SimpleShader.Frame f, int w, int h, float[] r, float[] g, float[] b, float[] dist) {
            this.viewProjection = new Matrix4d(f.inverseViewProjection()).invert();
            this.cam = f.camera();
            this.w = w; this.h = h;
            this.r = r; this.g = g; this.b = b; this.dist = dist;
            // The view direction, to stop at points behind the camera.
            Vector3d centre = f.inverseViewProjection().transformProject(new Vector3d(0, 0, 1)).sub(cam).normalize();
            fx = centre.x; fy = centre.y; fz = centre.z;
            tilesX = (w + TILE - 1) / TILE;
            state = new byte[w * h];
        }

        /** {@code recording}: only note which pixels trace a reflection, returning a black one that hides the sky. */
        Tracer tracer(boolean recording) {
            return new Tracer(recording);
        }

        /** Once every pixel has its distance, and before tracing reflections. */
        void index() {
            float[] near = new float[tilesX * h];
            Parallel.rows((h + TILE - 1) / TILE, () -> ty -> {
                for (int y = ty * TILE; y < Math.min(h, ty * TILE + TILE); y++) {
                    int o = y * tilesX;
                    if (y == ty * TILE) java.util.Arrays.fill(near, o, o + tilesX, Float.POSITIVE_INFINITY);
                    else System.arraycopy(near, o - tilesX, near, o, tilesX);
                    for (int x = 0; x < w; x++) {
                        int t = o + x / TILE;
                        near[t] = Math.min(near[t], dist[y * w + x]);
                    }
                }
            });
            nearest = near;
        }

        /** One thread's reflections. */
        final class Tracer {
            private final boolean recording;
            /** Rows before this one are shaded. */
            private int row;
            /** Whether the current pixel traced a reflection, and whether one showed a pixel that {@link #REFLECTS}. */
            boolean traced, waits;
            /** The pixel of the last {@link #project}. */
            private int px, py;

            private Tracer(boolean recording) {
                this.recording = recording;
            }

            void startPixel(int y) {
                row = y;
                traced = waits = false;
            }

            /** Returns how much of the reflection was found (0-1, fading towards the picture's edges) and its colour. */
            double trace(double ox, double oy, double oz, double dx, double dy, double dz, double[] out) {
                traced = true;
                if (recording) {
                    out[0] = out[1] = out[2] = 0;
                    return 1;
                }
                // The ray relative to the camera and in clip space, where both are linear in t.
                Matrix4d m = viewProjection;
                qx = ox - cam.x; qy = oy - cam.y; qz = oz - cam.z;
                this.dx = dx; this.dy = dy; this.dz = dz;
                front = qx * fx + qy * fy + qz * fz; frontD = dx * fx + dy * fy + dz * fz;
                clipX = m.m00() * ox + m.m10() * oy + m.m20() * oz + m.m30(); clipXD = m.m00() * dx + m.m10() * dy + m.m20() * dz;
                clipY = m.m01() * ox + m.m11() * oy + m.m21() * oz + m.m31(); clipYD = m.m01() * dx + m.m11() * dy + m.m21() * dz;
                clipW = m.m03() * ox + m.m13() * oy + m.m23() * oz + m.m33(); clipWD = m.m03() * dx + m.m13() * dy + m.m23() * dz;
                double t = 0, dt = 0.35, prevT = 0;
                for (int s = 0; s < STEPS; s++) {
                    prevT = t;
                    t += dt;
                    dt *= 1.13;
                    int j = project(t);
                    if (j == -1) return 0;
                    if (j == -2) continue;
                    double rd2 = distance2(t);
                    float near = nearest[Math.min(row - 1, py / TILE * TILE + TILE - 1) * tilesX + px / TILE];
                    if (rd2 < (double) near * near) continue;
                    double sd = dist[j];
                    if (!Double.isFinite(sd)) continue;
                    if (rd2 < sd * sd) continue;
                    if (Math.sqrt(rd2) - sd > Math.max(1.5, sd * 0.04) + dt * 1.5) continue; // passed behind something
                    // Narrow down where the ray meets the surface.
                    double lo = prevT, hi = t;
                    for (int k = 0; k < 5; k++) {
                        double mid = (lo + hi) * 0.5;
                        int mj = project(mid);
                        if (mj >= 0 && Double.isFinite(dist[mj]) && distance2(mid) >= (double) dist[mj] * dist[mj]) { hi = mid; j = mj; } else lo = mid;
                    }
                    if (state[j] != 0) waits = true;
                    out[0] = r[j]; out[1] = g[j]; out[2] = b[j];
                    // Fade out towards the edges of the picture, where the reflected object may be cut off.
                    int x = j % w, y = j / w;
                    double edge = Math.min(Math.min(x, w - 1 - x) / (w * 0.06), y / (h * 0.06));
                    return Math.clamp(edge, 0, 1);
                }
                return 0;
            }

            /** The ray of the current {@link #trace}, relative to the camera, along it and in clip space. */
            private double qx, qy, qz, dx, dy, dz, front, frontD, clipX, clipXD, clipY, clipYD, clipW, clipWD;

            private double distance2(double t) {
                double x = qx + dx * t, y = qy + dy * t, z = qz + dz * t;
                return x * x + y * y + z * z;
            }

            /**
             * Pixel the point at t along the ray is drawn at, -1 when off screen or behind the camera, -2 when that
             * pixel isn't shaded yet.
             */
            private int project(double t) {
                if (front + frontD * t < 0.05) return -1;
                double inv = 1 / (clipW + clipWD * t);
                double x = (clipX + clipXD * t) * inv, y = (clipY + clipYD * t) * inv;
                if (x < -1 || x >= 1 || y < -1 || y >= 1) return -1;
                // Just below 1, x + 1 can round up to 2.
                px = Math.min(w - 1, (int) ((x + 1) * 0.5 * w));
                py = h - 1 - Math.min(h - 1, (int) ((y + 1) * 0.5 * h));
                if (py >= row) return -2;
                return py * w + px;
            }
        }
    }

    /**
     * Which samples of each pixel's supersampled block show the background (nothing drawn): bit
     * {@code row * scale + column}, in the framebuffer's orientation, like {@link GBuffer#opaqueSample}.
     */
    private static short[] backgroundSamples(double[] depth, int w, int h, int fbW, int scale) {
        short[] mask = new short[w * h];
        Parallel.rows(h, () -> y -> {
            int fbY = (h - 1 - y) * scale;
            for (int x = 0; x < w; x++) {
                int m = 0;
                for (int sy = 0; sy < scale; sy++) {
                    int row = (fbY + sy) * fbW + x * scale;
                    for (int sx = 0; sx < scale; sx++) if (Double.isInfinite(depth[row + sx])) m |= 1 << (sy * scale + sx);
                }
                mask[y * w + x] = (short) m;
            }
        });
        return mask;
    }

    /**
     * Unit view directions through points of the picture, by normalised device coordinates. Unprojecting a point on
     * the far plane and subtracting the camera is linear in x and y up to a positive factor, which normalising removes.
     */
    static final class ViewRays {
        private final double ax, ay, az, bx, by, bz, cx, cy, cz;

        ViewRays(Matrix4dc inverseViewProjection, Vector3d cam) {
            Matrix4dc m = inverseViewProjection;
            double s = m.m23() + m.m33() < 0 ? -1 : 1;
            ax = s * (m.m00() - cam.x * m.m03()); ay = s * (m.m01() - cam.y * m.m03()); az = s * (m.m02() - cam.z * m.m03());
            bx = s * (m.m10() - cam.x * m.m13()); by = s * (m.m11() - cam.y * m.m13()); bz = s * (m.m12() - cam.z * m.m13());
            double w = m.m23() + m.m33();
            cx = s * (m.m20() + m.m30() - cam.x * w); cy = s * (m.m21() + m.m31() - cam.y * w); cz = s * (m.m22() + m.m32() - cam.z * w);
        }

        void through(double ndcX, double ndcY, double[] out) {
            double x = ax * ndcX + bx * ndcY + cx, y = ay * ndcX + by * ndcY + cy, z = az * ndcX + bz * ndcY + cz;
            double l = Math.sqrt(x * x + y * y + z * z);
            out[0] = x / l; out[1] = y / l; out[2] = z / l;
        }
    }

    /**
     * The view direction of each pixel, through the sample the G-buffer kept its opaque surface at (the centre one if
     * there is none), in float precision. Worked out where it's needed instead of stored: three picture-sized arrays
     * would take 100 MB at 4K.
     */
    record PixelRays(ViewRays rays, GBuffer gb, int w, int h, int fbW, int fbH) {
        void at(int x, int y, double[] out) {
            int i = y * w + x, scale = gb.scale;
            int os = gb.hasOpaque(i) ? gb.opaqueSample(i) : gb.centre;
            rays.through((x * scale + os % scale + 0.5) / fbW * 2 - 1, ((h - 1 - y) * scale + os / scale + 0.5) / fbH * 2 - 1, out);
            out[0] = (float) out[0]; out[1] = (float) out[1]; out[2] = (float) out[2];
        }
    }

    /**
     * Whether a point in the air is on a leaf block sticking out of its block ({@link BushyLeaves}): there's a leaf
     * block among all 26 neighbours, since the planes' corners cross block edges.
     */
    private static boolean leavesAround(LightBlockers.View blockers, double x, double y, double z) {
        int bx = Mth.floor(x), by = Mth.floor(y), bz = Mth.floor(z);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if ((dx != 0 || dy != 0 || dz != 0) && blockers.at(bx + dx, by + dy, bz + dz) == LightBlockers.LEAVES) return true;
                }
            }
        }
        return false;
    }

    /** sRGB 0-255 to linear. */
    private static final double[] LINEAR_8 = new double[256];
    static {
        for (int i = 0; i < 256; i++) LINEAR_8[i] = toLinear(i / 255.0);
    }

    /** Sky and block light of {@link #lightSurface} for each light level, out of {@code levels - 1}. */
    private record Light(double[] skyVis, double[] torch) {
        static Light of(int levels) {
            double[] skyVis = new double[levels], torch = new double[levels];
            for (int i = 0; i < levels; i++) {
                double v = i / (double) (levels - 1);
                skyVis[i] = Math.pow(v, 2.4) * SHADE;
                torch[i] = 2.2 * Math.pow(v, 3.2);
            }
            return new Light(skyVis, torch);
        }
    }

    /** The G-buffer's 8-bit light and the distant terrain's saved light levels. */
    private static final Light LIGHT_255 = Light.of(256), LIGHT_15 = Light.of(16);

    /** How a surface is lit: solid, leaves (and vines, which keep their normal), or plants (lit with an up normal). */
    private static final int SOLID = 0, LEAVES = 1, PLANT = 2;

    private static int material(BlockState state) {
        // Air is in #replaceable too; what's found there is an entity, not a plant.
        if (state.isAir()) return SOLID;
        Block block = state.getBlock();
        if (block instanceof LeavesBlock || block instanceof VineBlock || block instanceof MultifaceBlock) return LEAVES;
        return state.is(BlockTags.REPLACEABLE) || state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS)
                || state.is(BlockTags.CROPS) ? PLANT : SOLID;
    }

    /**
     * Fraction of light reaching a point (voxel walk; leaves let some light through). A point inside a leaf block
     * (an inner face, seen through the gaps of the leaves) gets the light through that block too.
     */
    private static double transmittanceToLight(LightBlockers.View blockers, double ox, double oy, double oz,
                                               double dx, double dy, double dz, int maxY) {
        int x = Mth.floor(ox), y = Mth.floor(oy), z = Mth.floor(oz);
        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        double tDeltaX = dx == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dx);
        double tDeltaY = dy == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dy);
        double tDeltaZ = dz == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / dz);
        double tMaxX = dx == 0 ? Double.POSITIVE_INFINITY : ((dx > 0 ? x + 1 - ox : ox - x) * tDeltaX);
        double tMaxY = dy == 0 ? Double.POSITIVE_INFINITY : ((dy > 0 ? y + 1 - oy : oy - y) * tDeltaY);
        double tMaxZ = dz == 0 ? Double.POSITIVE_INFINITY : ((dz > 0 ? z + 1 - oz : oz - z) * tDeltaZ);
        double t = blockers.at(x, y, z) == LightBlockers.LEAVES ? LEAF_TRANSMITTANCE : 1;
        // Rising towards the light, a ray above everything it can still reach meets nothing more.
        boolean up = dy > 0;
        int cx = x >> 4, cz = z >> 4, reachTop = up ? blockers.reachTop(x, z, MAX_SHADOW_STEPS) : Integer.MAX_VALUE;
        for (int i = 0; i < MAX_SHADOW_STEPS; i++) {
            if (tMaxX < tMaxY && tMaxX < tMaxZ) { x += stepX; tMaxX += tDeltaX; }
            else if (tMaxY < tMaxZ) { y += stepY; tMaxY += tDeltaY; }
            else { z += stepZ; tMaxZ += tDeltaZ; }
            if (y > maxY) return t;
            if (up && ((x >> 4) != cx || (z >> 4) != cz)) {
                cx = x >> 4;
                cz = z >> 4;
                reachTop = blockers.reachTop(x, z, MAX_SHADOW_STEPS - 1 - i);
            }
            if (y > reachTop) return t;
            byte kind = blockers.at(x, y, z);
            if (kind == LightBlockers.LEAVES) {
                t *= LEAF_TRANSMITTANCE;
                if (t < 0.04) return 0;
            } else if (kind == LightBlockers.OPAQUE) {
                return 0;
            }
        }
        return t;
    }

    /**
     * Screen-space ambient occlusion (after Alchemy AO), at half resolution at 1080p and in as many cells as that in
     * bigger pictures (it's soft): how much of the hemisphere above each
     * surface the geometry around it on screen covers, within {@link #AO_RADIUS} blocks. 1 = open, also where
     * there's no surface. Darkens canopy interiors, plants and the ground under trees, which Minecraft's corner
     * shading leaves alone.
     */
    private static Occlusion ambientOcclusion(float[] dist, PixelRays pixelRays, GBuffer gb, byte[] mat,
                                            int w, int h, double pixelAngle) {
        int f = Math.max(2, (int) Math.round(2 * Math.sqrt(w * (double) h / (1920 * 1080)))), hw = (w + f - 1) / f, hh = (h + f - 1) / f, m = hw * hh;
        float[] hd = new float[m], px = new float[m], py = new float[m], pz = new float[m], nx = new float[m], ny = new float[m], nz = new float[m];
        double[] ray = new double[3];
        for (int y = 0; y < hh; y++) {
            for (int x = 0; x < hw; x++) {
                int pxX = Math.min(w - 1, x * f), pxY = Math.min(h - 1, y * f);
                int j = y * hw + x, i = pxY * w + pxX;
                float d = dist[i];
                hd[j] = d;
                if (!Float.isFinite(d)) continue;
                pixelRays.at(pxX, pxY, ray);
                px[j] = (float) (ray[0] * d); py[j] = (float) (ray[1] * d); pz[j] = (float) (ray[2] * d);
                if (mat[i] == PLANT) { ny[j] = 1; continue; }
                int np = gb.normal[i];
                double sx = GBuffer.nx(np), sy = GBuffer.ny(np), sz = GBuffer.nz(np);
                double flip = sx * ray[0] + sy * ray[1] + sz * ray[2] > 0 ? -1 : 1;
                nx[j] = (float) (sx * flip); ny[j] = (float) (sy * flip); nz[j] = (float) (sz * flip);
            }
        }
        float[] ao = new float[m];
        double r2 = AO_RADIUS * AO_RADIUS;
        Parallel.rows(hh, () -> y -> {
            for (int x = 0; x < hw; x++) {
                int j = y * hw + x;
                if (!Float.isFinite(hd[j])) { ao[j] = 1; continue; }
                double radius = Math.clamp(AO_RADIUS / (hd[j] * pixelAngle * f), 1.5, 40);
                int spiral = ((x & 3) * 4 + (y & 3)) * AO_SAMPLES;
                double sum = 0;
                for (int k = 0; k < AO_SAMPLES; k++) {
                    double rr = radius * AO_SPIRAL_R[k];
                    int sx = x + (int) Math.round(AO_SPIRAL_COS[spiral + k] * rr), sy = y + (int) Math.round(AO_SPIRAL_SIN[spiral + k] * rr);
                    if (sx < 0 || sy < 0 || sx >= hw || sy >= hh) continue;
                    int s = sy * hw + sx;
                    if (!Float.isFinite(hd[s])) continue;
                    double vx = px[s] - px[j], vy = py[s] - py[j], vz = pz[s] - pz[j], vv = vx * vx + vy * vy + vz * vz;
                    if (vv < 1e-6 || vv > r2) continue;
                    double cos = (vx * nx[j] + vy * ny[j] + vz * nz[j]) / Math.sqrt(vv);
                    sum += Math.max(0, cos - 0.1) * (1 - vv / r2);
                }
                ao[j] = (float) Math.max(0.4, 1 - 2.0 * sum / AO_SAMPLES);
            }
        });
        softenShadows(ao, hd, hw, hh, 2);
        return new Occlusion(ao, hd, f, hw, hh);
    }

    /** The ambient occlusion at full resolution, from the low-resolution neighbours at a similar distance. */
    private record Occlusion(float[] ao, float[] hd, int f, int hw, int hh) {
        float at(int x, int y, float d) {
            if (!Float.isFinite(d)) return 1;
            double fx = Math.clamp(x / (double) f, 0, hw - 1), fy = Math.clamp(y / (double) f, 0, hh - 1);
            int x0 = (int) fx, y0 = (int) fy;
            // Open all around: the average is exactly 1.
            boolean open = true;
            for (int k = 0; k < 4 && open; k++) {
                int s = Math.min(hh - 1, y0 + (k >> 1)) * hw + Math.min(hw - 1, x0 + (k & 1));
                open = ao[s] == 1 || !Float.isFinite(hd[s]);
            }
            if (open) return 1;
            double sum = 0, wsum = 0, near = 1 / (0.03 * d + 0.05);
            for (int k = 0; k < 4; k++) {
                int xx = Math.min(hw - 1, x0 + (k & 1)), yy = Math.min(hh - 1, y0 + (k >> 1));
                int s = yy * hw + xx;
                if (!Float.isFinite(hd[s])) continue;
                double rel = (hd[s] - d) * near;
                double wt = ((k & 1) == 1 ? fx - x0 : 1 - (fx - x0)) * ((k >> 1) == 1 ? fy - y0 : 1 - (fy - y0)) + 1e-3;
                wt *= EXP_NEG.at(rel * rel);
                sum += ao[s] * wt;
                wsum += wt;
            }
            return wsum > 1e-6 ? (float) (sum / wsum) : 1;
        }
    }

    /**
     * Separable blur that only mixes pixels at a similar distance, so shadows don't bleed across edges. Writes the
     * result back into {@code shadow}, which saves a picture-sized array.
     */
    private static float[] softenShadows(float[] shadow, float[] dist, int w, int h, int r) {
        float[] tmp = new float[shadow.length], out = shadow;
        double[] tent = new double[2 * r + 1];
        for (int k = -r; k <= r; k++) tent[k + r] = 1 - Math.abs(k) / (r + 1.0);
        for (int pass = 0; pass < 2; pass++) {
            float[] src = pass == 0 ? shadow : tmp, dst = pass == 0 ? tmp : out;
            boolean across = pass == 0;
            Parallel.rows(h, () -> y -> {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    float di = dist[i];
                    if (!Float.isFinite(di)) { dst[i] = src[i]; continue; }
                    // Fully lit or fully shaded all around (most of the picture): the average is exactly that.
                    float v = src[i];
                    boolean same = v == 0 || v == 1;
                    for (int k = -r; k <= r && same; k++) {
                        int xx = across ? x + k : x, yy = across ? y : y + k;
                        if (xx >= 0 && yy >= 0 && xx < w && yy < h) same = src[yy * w + xx] == v;
                    }
                    if (same) { dst[i] = v; continue; }
                    double sum = 0, wsum = 0, near = 1 / (0.03 * di + 0.05);
                    for (int k = -r; k <= r; k++) {
                        int xx = across ? x + k : x, yy = across ? y : y + k;
                        if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                        int j = yy * w + xx;
                        float dj = dist[j];
                        if (!Float.isFinite(dj)) continue;
                        double rel = (dj - di) * near;
                        double wt = EXP_NEG.at(rel * rel) * tent[k + r];
                        sum += src[j] * wt;
                        wsum += wt;
                    }
                    dst[i] = wsum > 0 ? (float) (sum / wsum) : src[i];
                }
            });
        }
        return out;
    }

    /** Exposure, bloom, AgX tone mapping, vignette, and back to 8-bit sRGB. */
    private static void finish(int[] px, float[] r, float[] g, float[] b, boolean[] surface, float[] meter, int w, int h,
                               PostcardsConfig.RealisticSettings st) {
        // Automatic exposure from log-average brightness (so the sun doesn't dominate). Metered mostly on the land
        // itself, before haze is added, like a photographer metering on the scene: the sky and a hazy horizon stay
        // bright instead of darkening everything. The sky still counts a little, so sunsets don't blow out.
        double all = logAverage(r, g, b, 1e-5);
        int surfaces = 0;
        for (boolean on : surface) if (on) surfaces++;
        double avg = all;
        if (surfaces > r.length / METER_STEP / 10) {
            double land = logAverage(meter, surface, 1e-5);
            // Very dark pockets (deep shade under trees) shouldn't push the exposure up much.
            land = logAverage(meter, surface, land * 0.3);
            avg = Math.exp(0.75 * Math.log(land) + 0.25 * Math.log(all));
        }
        // Adapt only partly to each scene, like the eye: a dark forest stays a little darker than an open field,
        // but nights and caves still get brightened enough to see (up to maxExposure).
        double metered = Math.clamp(0.10 / Math.pow(avg, 0.85) / Math.pow(0.05, 0.15), 0.45, st.maxExposure);
        // Highlight protection: keep the brightest tenth of the picture (often the sky at sunset) out of the range
        // where the tone curve washes colours out to white, and small, very bright areas too, such as the ground
        // around torches at night.
        double[] bright = percentiles(r, g, b, 0.9, 0.995);
        double exposure = Math.min(Math.min(metered, 0.8 / Math.max(bright[0], 1e-6)), 3.2 / Math.max(bright[1], 1e-6)) * st.exposure;
        // How much of a night scene this is, for night vision below.
        double night = smoothstep(3.5, 12, exposure);
        io.github.kunaigear.postcards.Postcards.LOGGER.debug("Realistic shader: average luminance {}, exposure {}",
                String.format("%.4f", avg), String.format("%.2f", exposure));

        int q = 4, bw = Math.max(1, w / q), bh = Math.max(1, h / q);
        float[] br = new float[bw * bh], bgn = new float[bw * bh], bb = new float[bw * bh], local = new float[bw * bh];
        if (st.clarity > 0) {
            // Clarity: the average brightness of each pixel's surroundings (log), to boost differences from it.
            for (int y = 0; y < bh; y++) {
                for (int x = 0; x < bw; x++) {
                    double sum = 0;
                    for (int yy = 0; yy < q; yy++) {
                        for (int xx = 0; xx < q; xx++) {
                            int i = Math.min(h - 1, y * q + yy) * w + Math.min(w - 1, x * q + xx);
                            sum += fastLog(Math.max(1e-5, 0.2126 * r[i] + 0.7152 * g[i] + 0.0722 * b[i]));
                        }
                    }
                    local[y * bw + x] = (float) (sum / (q * q));
                }
            }
            for (int pass = 0; pass < 2; pass++) {
                Throttle.checkpoint();
                boxBlur(local, bw, bh, 6);
            }
        }
        if (st.bloom > 0) {
            for (int y = 0; y < bh; y++) {
                for (int x = 0; x < bw; x++) {
                    double sr = 0, sg = 0, sb = 0;
                    for (int yy = 0; yy < q; yy++) {
                        for (int xx = 0; xx < q; xx++) {
                            int i = Math.min(h - 1, y * q + yy) * w + Math.min(w - 1, x * q + xx);
                            sr += r[i]; sg += g[i]; sb += b[i];
                        }
                    }
                    double k = exposure / (q * q);
                    sr *= k; sg *= k; sb *= k;
                    double lum = 0.2126 * sr + 0.7152 * sg + 0.0722 * sb;
                    double kk = Math.max(0, lum - 0.8) / Math.max(lum, 1e-6);
                    int i = y * bw + x;
                    br[i] = (float) Math.min(sr * kk, 40); bgn[i] = (float) Math.min(sg * kk, 40); bb[i] = (float) Math.min(sb * kk, 40);
                }
            }
            for (int pass = 0; pass < 3; pass++) {
                Throttle.checkpoint();
                boxBlur(br, bw, bh, 4); boxBlur(bgn, bw, bh, 4); boxBlur(bb, bw, bh, 4);
            }
        }

        double cx = w / 2.0, cy = h / 2.0, maxR = Math.sqrt(cx * cx + cy * cy);
        AgX agx = new AgX(st.saturation, st.contrast);
        // Darkening by the squared distance from the centre (1 = a corner).
        Curve vignette = new Curve(4096, 1, d2 -> 1 - st.vignette * Math.pow(d2, 1.2));
        Parallel.rows(h, () -> {
            double[] c = new double[3];
            return y -> {
                for (int x = 0; x < w; x++) {
                    int i = y * w + x;
                    int bi = Math.min(bh - 1, y / q) * bw + Math.min(bw - 1, x / q);
                    c[0] = r[i] * exposure + br[bi] * st.bloom;
                    c[1] = g[i] * exposure + bgn[bi] * st.bloom;
                    c[2] = b[i] * exposure + bb[bi] * st.bloom;
                    if (st.clarity > 0) {
                        double lum = 0.2126 * r[i] + 0.7152 * g[i] + 0.0722 * b[i];
                        double f = CLARITY.at(Math.clamp((fastLog(Math.max(lum, 1e-5)) - local[bi]) * st.clarity, -0.45, 0.45) + 0.45);
                        c[0] *= f; c[1] *= f; c[2] *= f;
                    }
                    if (night > 0) {
                        double lum = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
                        double k = 0.6 * night * (1 - smoothstep(0.02, 0.3, lum));
                        c[0] += (lum * 0.72 - c[0]) * k;
                        c[1] += (lum * 0.92 - c[1]) * k;
                        c[2] += (lum * 1.35 - c[2]) * k;
                    }
                    agx.apply(c);
                    double dx = (x - cx) / maxR, dy = (y - cy) / maxR;
                    double v = vignette.at(Math.min(1, dx * dx + dy * dy));
                    // From here on r, g, b hold the finished picture (sRGB, 0-1).
                    r[i] = (float) SRGB.at(c[0] * v); g[i] = (float) SRGB.at(c[1] * v); b[i] = (float) SRGB.at(c[2] * v);
                }
            };
        });
        sharpen(px, r, g, b, w, h, st.sharpness);
    }

    /**
     * Contrast-adaptive sharpening (after AMD's CAS): sharpens less where the picture already has strong edges, so
     * there are no halos. Then quantises to 8 bits, with a little noise that hides banding in smooth skies. In float
     * loops over one row and channel at a time, which are about twice as fast as a loop over pixels in doubles.
     */
    private static void sharpen(int[] px, float[] r, float[] g, float[] b, int w, int h, double sharpness) {
        float[][] ch = {r, g, b};
        float k = (float) (-0.2 * sharpness);
        Parallel.rows(h, () -> {
            float[] dither = new float[w], out = new float[w];
            int[][] q = new int[3][w];
            return y -> {
                int up = Math.max(0, y - 1) * w, down = Math.min(h - 1, y + 1) * w, row = y * w;
                int hy = y * 668265263 + 7 * 1274126177;
                for (int x = 0; x < w; x++) {
                    int hsh = x * 374761393 + hy;
                    hsh = (hsh ^ (hsh >>> 13)) * 1103515245;
                    hsh ^= hsh >>> 16;
                    dither[x] = ((hsh & 0x7FFFFFFF) * (1f / 0x7FFFFFFF) - 0.5f) * (1f / 255);
                }
                for (int c = 0; c < 3; c++) {
                    float[] a = ch[c];
                    if (sharpness > 0 && w > 2) {
                        for (int x = 1; x < w - 1; x++) {
                            out[x] = cas(a[row + x], a[up + x], a[down + x], a[row + x + 1], a[row + x - 1], k);
                        }
                        out[0] = cas(a[row], a[up], a[down], a[row + 1], a[row], k);
                        out[w - 1] = cas(a[row + w - 1], a[up + w - 1], a[down + w - 1], a[row + w - 1], a[row + w - 2], k);
                    } else {
                        System.arraycopy(a, row, out, 0, w);
                    }
                    int[] qc = q[c];
                    for (int x = 0; x < w; x++) qc[x] = (int) (Math.min(Math.max(out[x] + dither[x], 0f), 1f) * 255 + 0.5f);
                }
                int[] q0 = q[0], q1 = q[1], q2 = q[2];
                for (int x = 0; x < w; x++) px[row + x] = 0xFF000000 | q0[x] << 16 | q1[x] << 8 | q2[x];
            };
        });
    }

    /** One channel of {@link #sharpen}: the pixel and its four neighbours; {@code k}: -0.2 x sharpness. */
    private static float cas(float c, float n, float s, float e, float wv, float k) {
        float mn = Math.min(c, Math.min(Math.min(n, s), Math.min(e, wv)));
        float mx = Math.max(c, Math.max(Math.max(n, s), Math.max(e, wv)));
        float amp = (float) Math.sqrt(Math.min(Math.max(Math.min(mn, 1 - mx) / Math.max(mx, 1e-5f), 0f), 1f));
        float wt = k * amp;
        return (c + wt * (n + s + e + wv)) / (1 + 4 * wt);
    }

    /** Luminance below which each given fraction of (every METER_STEP-th) pixel lies; the sun's disc is ignored. */
    private static double[] percentiles(float[] r, float[] g, float[] b, double... fractions) {
        int m = (r.length + METER_STEP - 1) / METER_STEP;
        double[] lum = new double[m];
        int k = 0;
        for (int i = 0; i < r.length; i += METER_STEP) lum[k++] = Math.min(0.2126 * r[i] + 0.7152 * g[i] + 0.0722 * b[i], 20);
        java.util.Arrays.sort(lum, 0, k);
        double[] out = new double[fractions.length];
        for (int j = 0; j < fractions.length; j++) out[j] = lum[Math.min(k - 1, (int) (k * fractions[j]))];
        return out;
    }

    /** Log-average luminance of every METER_STEP-th pixel. */
    private static double logAverage(float[] r, float[] g, float[] b, double floor) {
        double sum = 0;
        int count = 0;
        for (int i = 0; i < r.length; i += METER_STEP) {
            sum += Math.log(Math.clamp(0.2126 * r[i] + 0.7152 * g[i] + 0.0722 * b[i], floor, 8));
            count++;
        }
        return Math.exp(sum / Math.max(1, count));
    }

    /** Log-average of the luminances where {@code mask} is set. */
    private static double logAverage(float[] lum, boolean[] mask, double floor) {
        double sum = 0;
        int count = 0;
        for (int i = 0; i < lum.length; i++) {
            if (!mask[i]) continue;
            sum += Math.log(Math.clamp(lum[i], floor, 8));
            count++;
        }
        return Math.exp(sum / Math.max(1, count));
    }

    private static void boxBlur(float[] a, int w, int h, int radius) {
        float[] tmp = new float[a.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float sum = 0;
                int cnt = 0;
                for (int k = -radius; k <= radius; k++) {
                    int xx = x + k;
                    if (xx >= 0 && xx < w) { sum += a[y * w + xx]; cnt++; }
                }
                tmp[y * w + x] = sum / cnt;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float sum = 0;
                int cnt = 0;
                for (int k = -radius; k <= radius; k++) {
                    int yy = y + k;
                    if (yy >= 0 && yy < h) { sum += tmp[yy * w + x]; cnt++; }
                }
                a[y * w + x] = sum / cnt;
            }
        }
    }

    private static void store(float[] r, float[] g, float[] b, int i, double[] c) {
        r[i] = (float) c[0]; g[i] = (float) c[1]; b[i] = (float) c[2];
    }

    static double smoothstep(double e0, double e1, double x) {
        double t = Math.clamp((x - e0) / (e1 - e0), 0, 1);
        return t * t * (3 - 2 * t);
    }

    static double toLinear(double v) {
        return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    static double toSrgb(double v) {
        v = Math.clamp(v, 0, 1);
        return v <= 0.0031308 ? v * 12.92 : 1.055 * Math.pow(v, 1 / 2.4) - 0.055;
    }

    private static final Curve SRGB = new Curve(16384, 1, RealisticShader::toSrgb);
    /** The clarity factor, exp(x) for x from -0.45 to 0.45, shifted to start at 0. */
    private static final Curve CLARITY = new Curve(4096, 0.9, x -> Math.exp(x - 0.45));
    /** ln(1 + x) for x from 0 to 1, for {@link #fastLog}. */
    private static final Curve LOG_MANTISSA = new Curve(8192, 1, Math::log1p);
    private static final double LN2 = Math.log(2);

    /** Natural logarithm of a positive normal number, within about 1e-8: the exponent plus a table for the rest. */
    static double fastLog(double v) {
        long bits = Double.doubleToRawLongBits(v);
        int exponent = (int) (bits >>> 52) - 1023;
        double mantissa = Double.longBitsToDouble(bits & 0x000FFFFFFFFFFFFFL | 0x3FF0000000000000L);
        return exponent * LN2 + LOG_MANTISSA.at(mantissa - 1);
    }

    /**
     * A function of 0 to {@code max} as a table, linearly interpolated, for the per-pixel curves of the finished
     * picture: within about 1e-6 of the function, far below one step of 8-bit colour, at a fraction of the cost of
     * {@link Math#pow}. Clamps to the ends.
     */
    static final class Curve {
        /** As floats, so the tables of a pixel's curves stay in the cache together. */
        private final float[] v;
        private final double scale;
        private final int last;

        Curve(int steps, double max, java.util.function.DoubleUnaryOperator f) {
            v = new float[steps + 1];
            for (int i = 0; i <= steps; i++) v[i] = (float) f.applyAsDouble(max * i / steps);
            scale = steps / max;
            last = steps;
        }

        double at(double x) {
            double p = x * scale;
            int i = (int) p;
            if (i >= last) return v[last];
            if (!(p > 0)) return v[0];
            return v[i] + (v[i + 1] - v[i]) * (p - i);
        }
    }

    /**
     * A function of a positive value that changes with its logarithm, as a table in steps of 1/64 of a doubling
     * between 2^lo and 2^hi, indexed by the bits of the value as a float: no logarithm needed. Linear in the value
     * within each step. Clamps to the ends.
     */
    static final class LogCurve {
        private static final int SHIFT = 23 - 6;
        private final float[] v;
        private final int first, last;

        LogCurve(double lo, double hi, java.util.function.DoubleUnaryOperator f) {
            first = Float.floatToRawIntBits((float) Math.scalb(1.0, (int) Math.floor(lo))) >> SHIFT;
            last = Float.floatToRawIntBits((float) Math.scalb(1.0, (int) Math.ceil(hi))) >> SHIFT;
            v = new float[last - first + 1];
            for (int i = 0; i < v.length; i++) v[i] = (float) f.applyAsDouble(Float.intBitsToFloat((first + i) << SHIFT));
        }

        double at(double x) {
            int bits = Float.floatToRawIntBits((float) x), i = (bits >> SHIFT) - first;
            if (i < 0) return v[0];
            if (i >= v.length - 1) return v[v.length - 1];
            return v[i] + (v[i + 1] - v[i]) * ((bits & ((1 << SHIFT) - 1)) * (1.0 / (1 << SHIFT)));
        }
    }

    /** Sky radiance for a view direction: atmosphere, sun and moon discs, stars and clouds. */
    static final class Sky implements Cloneable {
        private final Atmosphere atm;
        private final Vector3d cam;
        private final double coverage, starBrightness, overcast, windX, windZ;
        private final double[] up = new double[3];
        private static final double SUN_COS = Math.cos(Math.toRadians(0.75)), MOON_COS = Math.cos(Math.toRadians(0.65));

        Sky(Atmosphere atm, Vector3d cam, PostcardsConfig.RealisticSettings st, double overcast, double starBrightness,
            long day, long timeOfDay) {
            this.atm = atm;
            this.cam = cam;
            this.overcast = overcast;
            this.starBrightness = starBrightness;
            // Cloud cover varies from day to day (and with the weather).
            double daily = Noise.hash((int) day, 17, 3);
            this.coverage = Math.clamp(st.clouds * (0.25 + 0.4 * daily) + overcast * 0.7, 0, 0.97);
            this.windX = day * 7919.0 + timeOfDay * 0.9;
            this.windZ = day * 3571.0 + timeOfDay * 0.35;
            atm.ambient(0, 1, 0, up);
        }

        /**
         * {@code full}: include sun and moon discs, stars and clouds. Haze uses only the atmosphere: with clouds,
         * every cloud near the horizon would tint the haze along its whole compass direction, which shows up as
         * streaks converging above the horizon.
         */
        /** Background colour for dimensions without a sky, instead of the atmosphere (null = normal sky). */
        double[] flat;
        /** The dimension's own faint light (the Nether has some, the overworld none). */
        double dimensionLight;

        void radiance(double dx, double dy, double dz, boolean full, double[] out) {
            radiance(dx, dy, dz, full, out, full);
        }

        private void radiance(double dx, double dy, double dz, boolean full, double[] out, boolean withClouds) {
            if (flat != null) {
                out[0] = flat[0]; out[1] = flat[1]; out[2] = flat[2];
                return;
            }
            atm.sky(dx, dy, dz, out);
            if (full) {
                double cs = dx * atm.sx + dy * atm.sy + dz * atm.sz;
                if (cs > SUN_COS) {
                    double rr = Math.min(1, (1 - cs) / (1 - SUN_COS));
                    double limb = 1 - 0.6 * (1 - Math.sqrt(1 - rr));
                    for (int k = 0; k < 3; k++) out[k] += Math.min(60, atm.sunIrradiance[k] * 9000) * limb;
                }
                double cm = dx * atm.mx + dy * atm.my + dz * atm.mz;
                if (cm > MOON_COS && atm.my > -0.05) {
                    for (int k = 0; k < 3; k++) out[k] += Math.min(1.2, atm.moonIrradiance[k] * 1800);
                }
                if (starBrightness > 0 && dy > 0) {
                    double hsh = Noise.hash((int) Math.floor(dx * 420), (int) Math.floor(dy * 420), (int) Math.floor(dz * 420));
                    if (hsh > 0.9978) {
                        double st = (hsh - 0.9978) / 0.0022;
                        double v = starBrightness * 0.02 * st * st * (1 - overcast);
                        out[0] += v * 0.9; out[1] += v * 0.95; out[2] += v;
                    }
                }
            }
            if (withClouds && dy > 0.005 && coverage > 0 && cam.y < CLOUD_TOP) {
                reflectedClouds(dx, dy, dz, cl);
                for (int k = 0; k < 3; k++) out[k] = out[k] * cl[3] + cl[k];
            }
        }

        private double[] cl = new double[4];

        /** The same sky for another thread: it shares the clouds worked out so far, with scratch space of its own. */
        Sky fork() {
            try {
                Sky s = (Sky) clone();
                s.cl = new double[4];
                s.corner = new double[4];
                s.shadowKey = Long.MIN_VALUE;
                s.shadowTile = null;
                return s;
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }

        /**
         * Clouds by direction for reflections, in cells of {@link #REFLECTION_CELL} by azimuth and elevation, each
         * worked out the first time a reflection needs it (NaN until then). Waves blur reflections, so they don't
         * need clouds for every pixel. One row of azimuths per elevation, made as needed. A cell's first value is
         * written last, with release semantics, so another thread that sees it also sees the rest.
         */
        private static final double REFLECTION_CELL = Math.toRadians(0.15);
        private static final int REFLECTION_AZ = (int) Math.ceil(2 * Math.PI / REFLECTION_CELL);
        private static final java.lang.invoke.VarHandle FLOATS = java.lang.invoke.MethodHandles.arrayElementVarHandle(float[].class);
        private final java.util.concurrent.atomic.AtomicReferenceArray<float[]> reflected =
                new java.util.concurrent.atomic.AtomicReferenceArray<>((int) Math.ceil(Math.PI / 2 / REFLECTION_CELL) + 2);
        private double[] corner = new double[4];

        private void reflectedClouds(double dx, double dy, double dz, double[] out) {
            // Azimuth from -pi to pi, like atan2(dz, dx), and elevation.
            double dh = Math.sqrt(dx * dx + dz * dz), az = dh > 0 ? Atmosphere.acos(Math.clamp(dx / dh, -1, 1)) : 0;
            double fa = ((dz < 0 ? -az : az) + Math.PI) / REFLECTION_CELL, fe = (Math.PI / 2 - Atmosphere.acos(Math.min(1, dy))) / REFLECTION_CELL;
            int a0 = (int) fa, e0 = Math.min((int) fe, reflected.length() - 2);
            double ta = fa - a0, te = fe - e0;
            out[0] = out[1] = out[2] = out[3] = 0;
            for (int j = 0; j < 4; j++) {
                int a = (a0 + (j & 1)) % REFLECTION_AZ, e = e0 + (j >> 1);
                float[] row = reflected.get(e);
                if (row == null) {
                    float[] fresh = new float[REFLECTION_AZ * 4];
                    java.util.Arrays.fill(fresh, Float.NaN);
                    row = reflected.compareAndExchange(e, null, fresh);
                    if (row == null) row = fresh;
                }
                if (Float.isNaN((float) FLOATS.getAcquire(row, a * 4))) {
                    double el = e * REFLECTION_CELL, ca = a * REFLECTION_CELL - Math.PI, ry = Math.sin(el);
                    if (ry > 0.005) {
                        cloud(Math.cos(el) * Math.cos(ca), ry, Math.cos(el) * Math.sin(ca), CLOUD_STEPS, 0.5, corner);
                    } else {
                        corner[0] = corner[1] = corner[2] = 0;
                        corner[3] = 1;
                    }
                    for (int k = 1; k < 4; k++) row[a * 4 + k] = (float) corner[k];
                    FLOATS.setRelease(row, a * 4, (float) corner[0]);
                }
                double wt = ((j & 1) == 0 ? 1 - ta : ta) * ((j >> 1) == 0 ? 1 - te : te);
                for (int k = 0; k < 4; k++) out[k] += row[a * 4 + k] * wt;
            }
        }
        /** The light of the haze in front of the picture, at the corners of cells of HAZE_CELL pixels (r, g, b). */
        private static final int HAZE_CELL = 8;
        private float[] hazeLight;
        private int hazeW;

        /**
         * The haze's light only depends on the view direction, which changes slowly across the picture: work it out
         * for a grid over it, for {@link #haze} to interpolate.
         */
        void prepareHaze(ViewRays rays, int w, int h) {
            hazeW = w / HAZE_CELL + 2;
            int rows = h / HAZE_CELL + 2;
            float[] hazeLight = this.hazeLight = new float[hazeW * rows * 3];
            int hazeW = this.hazeW;
            Parallel.rows(rows, () -> {
                double[] d = new double[3], c = new double[3];
                return gy -> {
                    for (int gx = 0; gx < hazeW; gx++) {
                        rays.through((gx * HAZE_CELL + 0.5) / w * 2 - 1, 1 - (gy * HAZE_CELL + 0.5) / h * 2, d);
                        double hy = Math.max(d[1], Atmosphere.HAZE_ELEVATION), hl = Math.sqrt(1 - hy * hy), dh = Math.sqrt(d[0] * d[0] + d[2] * d[2]);
                        radiance(dh > 1e-6 ? d[0] / dh * hl : hl, hy, dh > 1e-6 ? d[2] / dh * hl : 0, false, c);
                        int o = (gy * hazeW + gx) * 3;
                        hazeLight[o] = (float) c[0]; hazeLight[o + 1] = (float) c[1]; hazeLight[o + 2] = (float) c[2];
                    }
                };
            });
        }

        /** The haze's light in front of pixel (x, y). */
        void haze(int x, int y, double[] out) {
            int gx = x / HAZE_CELL, gy = y / HAZE_CELL;
            double tx = (x % HAZE_CELL) * (1.0 / HAZE_CELL), ty = (y % HAZE_CELL) * (1.0 / HAZE_CELL);
            int o = (gy * hazeW + gx) * 3, o2 = o + hazeW * 3;
            float[] l = hazeLight;
            for (int k = 0; k < 3; k++) {
                double top = l[o + k] + (l[o + 3 + k] - l[o + k]) * tx, bottom = l[o2 + k] + (l[o2 + 3 + k] - l[o2 + k]) * tx;
                out[k] = top + (bottom - top) * ty;
            }
        }

        /** Clouds over the picture in cells of cloudCell pixels: light (r, g, b) and what's left of the sky behind (a). */
        private float[] cloudLight;
        private int cloudW, cloudH, cloudCell = 2;

        /**
         * Sky behind the picture at a pixel: the sky as {@link #radiance} draws it, with clouds from the half
         * resolution layer made by {@link #prepareClouds}.
         */
        /** How much of the sky behind pixel (x, y) the clouds let through. */
        double cloudTransmittance(int x, int y) {
            if (cloudLight == null) return 1;
            float a = cloudLight[(Math.min(cloudH - 1, y / cloudCell) * cloudW + Math.min(cloudW - 1, x / cloudCell)) * 4 + 3];
            return a < 0 ? 1 : a;
        }

        void background(int x, int y, double dx, double dy, double dz, double[] out) {
            radiance(dx, dy, dz, true, out, false);
            if (cloudLight == null || dy <= 0.005) return;
            // Bilinear, from the cells that were computed.
            double fx = (x + 0.5) / cloudCell - 0.5, fy = (y + 0.5) / cloudCell - 0.5;
            int x0 = Mth.floor(fx), y0 = Mth.floor(fy);
            double tx = fx - x0, ty = fy - y0, wsum = 0, r = 0, g = 0, b = 0, a = 0;
            for (int j = 0; j < 2; j++) {
                for (int i = 0; i < 2; i++) {
                    int cx = Math.clamp(x0 + i, 0, cloudW - 1), cy = Math.clamp(y0 + j, 0, cloudH - 1), c = (cy * cloudW + cx) * 4;
                    if (cloudLight[c + 3] < 0) continue;
                    double wt = (i == 0 ? 1 - tx : tx) * (j == 0 ? 1 - ty : ty) + 1e-4;
                    r += cloudLight[c] * wt; g += cloudLight[c + 1] * wt; b += cloudLight[c + 2] * wt; a += cloudLight[c + 3] * wt;
                    wsum += wt;
                }
            }
            if (wsum <= 0) {
                cloud(dx, dy, dz, CLOUD_STEPS, 0.5, cl);
                r = cl[0]; g = cl[1]; b = cl[2]; a = cl[3];
            } else {
                r /= wsum; g /= wsum; b /= wsum; a /= wsum;
            }
            out[0] = out[0] * a + r; out[1] = out[1] * a + g; out[2] = out[2] * a + b;
        }

        /**
         * Marches the clouds for every pixel where the sky can show (also through terrain fading into it), then blurs
         * them a little: each ray starts at a slightly different depth (a dither), which the blur turns into smooth
         * gradients. In cells of 2x2 pixels at 1080p, and as many cells as that in bigger pictures: they're soft.
         */
        void prepareClouds(ViewRays rays, int w, int h, float[] dist, short[] bgMask, double fadeStart) {
            if (flat != null || coverage <= 0 || cam.y >= CLOUD_TOP) return;
            int cell = cloudCell = Math.max(2, (int) Math.round(2 * Math.sqrt(w * (double) h / (1920 * 1080))));
            cloudW = (w + cell - 1) / cell; cloudH = (h + cell - 1) / cell;
            float[] c = new float[cloudW * cloudH * 4];
            int cloudW = this.cloudW;
            Parallel.rows(cloudH, () -> {
                double[] d = new double[3], cl = new double[4];
                return y -> {
                    for (int x = 0; x < cloudW; x++) {
                        int o = (y * cloudW + x) * 4;
                        // Not needed where the cell's pixels are all solid terrain, closer than where it fades into the sky.
                        boolean needed = false;
                        for (int j = 0; j < cell && !needed; j++) {
                            for (int i = 0; i < cell && !needed; i++) {
                                int p = Math.min(h - 1, y * cell + j) * w + Math.min(w - 1, x * cell + i);
                                needed = !(dist[p] < fadeStart) || bgMask[p] != 0;
                            }
                        }
                        if (!needed) { c[o + 3] = -1; continue; }
                        double ndcX = (x * cell + cell / 2.0) / w * 2 - 1, ndcY = 1 - (y * cell + cell / 2.0) / h * 2;
                        rays.through(ndcX, ndcY, d);
                        double dx = d[0], dy = d[1], dz = d[2];
                        if (dy <= 0.005) { c[o + 3] = 1; continue; }
                        // Interleaved gradient noise: a dither that blurs out evenly.
                        double ign = (52.9829189 * ((0.06711056 * x + 0.00583715 * y) % 1.0)) % 1.0;
                        cloud(dx, dy, dz, CLOUD_STEPS, ign, cl);
                        c[o] = (float) cl[0]; c[o + 1] = (float) cl[1]; c[o + 2] = (float) cl[2]; c[o + 3] = (float) cl[3];
                    }
                };
            });
            cloudLight = blurClouds(c, cloudW, cloudH);
        }

        /** 5-tap separable blur over the computed cells only. */
        private static float[] blurClouds(float[] c, int w, int h) {
            double[] k = {1, 4, 6, 4, 1};
            float[] tmp = new float[c.length], out = new float[c.length];
            for (int pass = 0; pass < 2; pass++) {
                float[] src = pass == 0 ? c : tmp, dst = pass == 0 ? tmp : out;
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        int o = (y * w + x) * 4;
                        if (src[o + 3] < 0) { dst[o + 3] = -1; continue; }
                        double r = 0, g = 0, b = 0, a = 0, ws = 0;
                        for (int t = -2; t <= 2; t++) {
                            int xx = pass == 0 ? x + t : x, yy = pass == 0 ? y : y + t;
                            if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                            int q = (yy * w + xx) * 4;
                            if (src[q + 3] < 0) continue;
                            double wt = k[t + 2];
                            r += src[q] * wt; g += src[q + 1] * wt; b += src[q + 2] * wt; a += src[q + 3] * wt;
                            ws += wt;
                        }
                        dst[o] = (float) (r / ws); dst[o + 1] = (float) (g / ws); dst[o + 2] = (float) (b / ws); dst[o + 3] = (float) (a / ws);
                    }
                }
            }
            return out;
        }

        /** Extinction of cloud at density 1, per block. */
        private static final double CLOUD_EXTINCTION = 0.045;
        private static final int CLOUD_STEPS = 32;
        private static final double[] LIGHT_STEPS = {18, 40, 85, 170};

        /**
         * Volumetric cumulus: a ray marched through the cloud layer. At each step, light from the sun (or moon) is
         * followed a little way towards it to find how much cloud it passes through. Light that is scattered many
         * times keeps the shaded parts of clouds grey instead of black; a forward-scattering phase function gives
         * them bright edges around the sun. Writes the clouds' light to {@code out[0..2]} and the fraction of the
         * sky behind that still shows to {@code out[3]}. {@code jitter} (0-1) shifts where the steps start.
         */
        private void cloud(double dx, double dy, double dz, int steps, double jitter, double[] out) {
            out[0] = out[1] = out[2] = 0;
            out[3] = 1;
            double t0 = Math.max(0, (CLOUD_BOTTOM - cam.y) / dy), t1 = (CLOUD_TOP - cam.y) / dy;
            if (t0 > 40000) return;
            t1 = Math.min(t1, t0 + 5000);
            boolean sunUp = atm.sy > 0;
            double lx = sunUp ? atm.sx : atm.mx, ly = sunUp ? atm.sy : atm.my, lz = sunUp ? atm.sz : atm.mz;
            double[] irr = sunUp ? atm.sunIrradiance : atm.moonIrradiance;
            double mu = dx * lx + dy * ly + dz * lz;
            // Two Henyey-Greenstein lobes (relative to isotropic): mostly forward, a little back.
            double phase = 0.75 * hg(mu, 0.65) + 0.25 * hg(mu, -0.2);
            double ds = (t1 - t0) / steps;
            double t = t0 + ds * jitter;
            double trans = 1, lr = 0, lg = 0, lb = 0;
            for (int i = 0; i < steps && trans > 0.02; i++, t += ds) {
                double px = cam.x + dx * t, py = cam.y + dy * t, pz = cam.z + dz * t;
                double rho = cloudDensity(px, py, pz, true);
                if (rho <= 0) continue;
                // Cloud between this point and the light.
                double od = 0, prev = 0;
                for (double lt : LIGHT_STEPS) {
                    double ld = cloudDensity(px + lx * lt, py + ly * lt, pz + lz * lt, false);
                    od += ld * (lt - prev);
                    prev = lt;
                }
                od *= CLOUD_EXTINCTION;
                // Multiple scattering (Wrenninge's approximation): ever weaker, wider, less directional octaves.
                double sun = Math.exp(-od) * phase + 0.5 * Math.exp(-od * 0.25) * (0.5 + 0.5 * phase)
                        + 0.3 * Math.exp(-od * 0.06);
                // Edges facing the light are a little darker than the inside of a sunlit cloud ("powder" effect).
                sun *= 1 - 0.35 * Math.exp(-rho * 2.5);
                double hf = (py - CLOUD_BOTTOM) / (CLOUD_TOP - CLOUD_BOTTOM);
                double amb = (0.5 + 0.5 * hf) * 1.05;
                double stepT = Math.exp(-rho * CLOUD_EXTINCTION * ds), k = trans * (1 - stepT);
                lr += k * (irr[0] * sun * 0.38 + up[0] / Math.PI * amb);
                lg += k * (irr[1] * sun * 0.38 + up[1] / Math.PI * amb);
                lb += k * (irr[2] * sun * 0.38 + up[2] / Math.PI * amb);
                trans *= stepT;
            }
            if (trans >= 1) return;
            // Far clouds fade into the sky near the horizon.
            double fade = Math.exp(-t0 / 22000) * smoothstep(0.005, 0.08, dy);
            double dim = 1 - 0.55 * overcast;
            out[0] = lr * dim * fade; out[1] = lg * dim * fade; out[2] = lb * dim * fade;
            out[3] = 1 - (1 - trans) * fade;
        }

        /** Henyey-Greenstein phase function, 1 = isotropic. */
        static double hg(double mu, double g) {
            double g2 = g * g;
            return (1 - g2) / Math.pow(1 + g2 - 2 * g * mu, 1.5);
        }

        /** Where clouds are, seen from above: 0 = clear sky, 1 = the thickest cloud. */
        private double cloudCover(double x, double z) {
            double px = (x + windX) / 1600.0, pz = (z + windZ) / 1600.0;
            // Domain warping breaks up the regular blobs into cumulus-like shapes.
            double wx = Noise.fbm(px * 0.7 + 3.1, pz * 0.7, 2) - 0.5, wz = Noise.fbm(px * 0.7, pz * 0.7 - 5.3, 2) - 0.5;
            double v = Noise.fbm(px * 2.2 + wx * 1.2, pz * 2.2 + wz * 1.2, 4);
            // The ramp doesn't shrink with the coverage below 0.35: on clear days the few clouds stay thin and
            // flat instead of reaching the top of the layer from a small base.
            return Math.clamp((v - (1 - coverage)) / Math.max(0.22, coverage / 1.6), 0, 1);
        }

        /** Cloud density at a point: flat bases, rounded tops where the cloud is thickest, eroded edges. */
        private double cloudDensity(double x, double y, double z, boolean detail) {
            double hf = (y - CLOUD_BOTTOM) / (CLOUD_TOP - CLOUD_BOTTOM);
            if (hf <= 0 || hf >= 1) return 0;
            double c = cloudCover(x, z);
            double shape = c * 1.3 - hf * hf * 1.15 - 0.08;
            shape *= smoothstep(0, 0.07, hf);
            if (shape <= 0) return 0;
            if (detail) {
                double n = Noise.fbm3((x + windX * 1.3) / 140, y / 140, (z + windZ * 1.3) / 140, 2);
                shape -= (n - 0.25) * 0.45 * (1 - Math.min(1, shape * 1.5));
            }
            return Math.clamp(shape * 1.8, 0, 1);
        }

        /** Sunlight let through by the clouds above a point. */
        double cloudShadow(double x, double y, double z) {
            // With a low sun, cloud shadows would stretch for kilometres into streaks; fade them out instead.
            double strength = 0.75 * smoothstep(0.18, 0.45, atm.sy);
            if (coverage <= 0 || strength <= 0 || y >= CLOUD_BOTTOM) return 1;
            double t = (CLOUD_BOTTOM + 60 - y) / atm.sy;
            return 1 - strength * smoothstep(0.02, 0.35, shadowCover(x + atm.sx * t, z + atm.sz * t));
        }

        /**
         * {@link #cloudCover} for cloud shadows, interpolated from cells of SHADOW_CELL blocks: the shadows are soft,
         * and the clouds' smallest features are about 90 blocks across. In tiles of SHADOW_TILE cells, made as needed
         * and shared by the forks (guarded by the map).
         */
        private static final int SHADOW_CELL = 4, SHADOW_TILE = 64;
        private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<float[]> shadowTiles = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        private long shadowKey = Long.MIN_VALUE;
        private float[] shadowTile;

        private double shadowCover(double x, double z) {
            double fx = x / SHADOW_CELL, fz = z / SHADOW_CELL;
            int cx = Mth.floor(fx), cz = Mth.floor(fz);
            int tileX = Math.floorDiv(cx, SHADOW_TILE), tileZ = Math.floorDiv(cz, SHADOW_TILE);
            long key = (long) tileX << 32 | (tileZ & 0xFFFFFFFFL);
            if (key != shadowKey) {
                float[] tile;
                synchronized (shadowTiles) {
                    tile = shadowTiles.get(key);
                }
                if (tile == null) {
                    // One more row and column than cells, for the corners on the far edges.
                    int n = SHADOW_TILE + 1;
                    tile = new float[n * n];
                    for (int j = 0; j < n; j++) {
                        for (int i = 0; i < n; i++) {
                            tile[j * n + i] = (float) cloudCover((double) (tileX * SHADOW_TILE + i) * SHADOW_CELL,
                                    (double) (tileZ * SHADOW_TILE + j) * SHADOW_CELL);
                        }
                    }
                    synchronized (shadowTiles) {
                        float[] had = shadowTiles.putIfAbsent(key, tile);
                        if (had != null) tile = had;
                    }
                }
                shadowTile = tile;
                shadowKey = key;
            }
            int n = SHADOW_TILE + 1, o = (cz - tileZ * SHADOW_TILE) * n + cx - tileX * SHADOW_TILE;
            double tx = fx - cx, tz = fz - cz;
            float[] c = shadowTile;
            return (c[o] * (1 - tx) + c[o + 1] * tx) * (1 - tz) + (c[o + n] * (1 - tx) + c[o + n + 1] * tx) * tz;
        }
    }

    /** Hash-based value noise. */
    static final class Noise {
        static double hash(int x, int y, int z) {
            int hsh = x * 374761393 + y * 668265263 + z * 1274126177;
            hsh = (hsh ^ (hsh >>> 13)) * 1103515245;
            hsh ^= hsh >>> 16;
            return (hsh & 0x7FFFFFFF) * (1.0 / 0x7FFFFFFF);
        }

        static double value(double x, double y) {
            int xi = Mth.floor(x), yi = Mth.floor(y);
            double fx = x - xi, fy = y - yi;
            double u = fx * fx * (3 - 2 * fx), v = fy * fy * (3 - 2 * fy);
            double a = hash(xi, yi, 0), b = hash(xi + 1, yi, 0), c = hash(xi, yi + 1, 0), d = hash(xi + 1, yi + 1, 0);
            return (a + (b - a) * u) * (1 - v) + (c + (d - c) * u) * v;
        }

        static double value3(double x, double y, double z) {
            int xi = Mth.floor(x), yi = Mth.floor(y), zi = Mth.floor(z);
            double fx = x - xi, fy = y - yi, fz = z - zi;
            double u = fx * fx * (3 - 2 * fx), v = fy * fy * (3 - 2 * fy), w = fz * fz * (3 - 2 * fz);
            double a = lerp(u, hash(xi, yi, zi), hash(xi + 1, yi, zi)), b = lerp(u, hash(xi, yi + 1, zi), hash(xi + 1, yi + 1, zi));
            double c = lerp(u, hash(xi, yi, zi + 1), hash(xi + 1, yi, zi + 1)), d = lerp(u, hash(xi, yi + 1, zi + 1), hash(xi + 1, yi + 1, zi + 1));
            return lerp(w, lerp(v, a, b), lerp(v, c, d));
        }

        private static double lerp(double t, double a, double b) {
            return a + (b - a) * t;
        }

        static double fbm3(double x, double y, double z, int octaves) {
            double sum = 0, amp = 0.5, norm = 0;
            for (int o = 0; o < octaves; o++) {
                sum += value3(x, y, z) * amp;
                norm += amp;
                x = x * 2.03 + 17.1;
                y = y * 2.03 + 4.3;
                z = z * 2.03 - 9.7;
                amp *= 0.5;
            }
            return sum / norm;
        }

        static double fbm(double x, double y, int octaves) {
            double sum = 0, amp = 0.5, norm = 0;
            for (int o = 0; o < octaves; o++) {
                sum += value(x, y) * amp;
                norm += amp;
                x = x * 2.03 + 17.1;
                y = y * 2.03 - 9.7;
                amp *= 0.5;
            }
            return sum / norm;
        }
    }

    /** AgX filmic tone mapping (Blender/Filament curve fit, as used by three.js). */
    static final class AgX {
        private static final double MIN_EV = -12.47393, MAX_EV = 4.026069;
        /** Linear values above this get {@link Math#pow} instead of the table. */
        private static final double GAMMA_MAX = 2;
        /** Linear sRGB -> Rec.2020 -> AgX inset, as one matrix (row-major). */
        private static final double[] INSET = multiply(new double[]{
                0.856627153315983, 0.0951212405381588, 0.0482516061458583,
                0.137318972929847, 0.761241990602591, 0.101439036467562,
                0.11189821299995, 0.0767994186031903, 0.811302368396859}, new double[]{
                0.6274, 0.3293, 0.0433,
                0.0691, 0.9195, 0.0113,
                0.0164, 0.0880, 0.8956});
        private final double saturation;
        /** The curve with the contrast, by the inset value (see {@link LogCurve}), and the display gamma. */
        private final LogCurve look;
        private final Curve gamma;

        AgX(double saturation, double contrast) {
            this.saturation = saturation;
            look = new LogCurve(MIN_EV, MAX_EV, v -> {
                double x = position(v);
                return contrast != 1 ? Math.pow(polynomial(x), contrast) : polynomial(x);
            });
            gamma = new Curve(8192, GAMMA_MAX, v -> Math.pow(v, 2.2));
        }

        void apply(double[] c) {
            double[] m = INSET;
            double ir = m[0] * c[0] + m[1] * c[1] + m[2] * c[2];
            double ig = m[3] * c[0] + m[4] * c[1] + m[5] * c[2];
            double ib = m[6] * c[0] + m[7] * c[1] + m[8] * c[2];
            // Look: contrast (power) and saturation in the display-encoded space.
            ir = look.at(ir); ig = look.at(ig); ib = look.at(ib);
            double luma = 0.2126 * ir + 0.7152 * ig + 0.0722 * ib;
            ir = luma + (ir - luma) * saturation; ig = luma + (ig - luma) * saturation; ib = luma + (ib - luma) * saturation;
            // AgX outset -> linear -> Rec.2020 -> linear sRGB.
            double or = 1.1271005818144368 * ir - 0.11060664309660323 * ig - 0.016493938717834573 * ib;
            double og = -0.1413297634984383 * ir + 1.157823702216272 * ig - 0.016493938717834257 * ib;
            double ob = -0.14132976349843826 * ir - 0.11060664309660294 * ig + 1.2519364065950405 * ib;
            or = linear(or); og = linear(og); ob = linear(ob);
            c[0] = Math.clamp(1.6605 * or - 0.5876 * og - 0.0728 * ob, 0, 1);
            c[1] = Math.clamp(-0.1246 * or + 1.1329 * og - 0.0083 * ob, 0, 1);
            c[2] = Math.clamp(-0.0182 * or - 0.1006 * og + 1.1187 * ob, 0, 1);
        }

        private double linear(double v) {
            return v <= 0 ? 0 : v < GAMMA_MAX ? gamma.at(v) : Math.pow(v, 2.2);
        }

        /** Where a value lies on the curve, 0-1 (log2, from MIN_EV to MAX_EV). */
        private static double position(double v) {
            v = Math.log(Math.max(v, 1e-10)) / LN2;
            return Math.clamp((v - MIN_EV) / (MAX_EV - MIN_EV), 0, 1);
        }

        private static double[] multiply(double[] a, double[] b) {
            double[] out = new double[9];
            for (int r = 0; r < 3; r++) for (int c = 0; c < 3; c++) for (int k = 0; k < 3; k++) out[r * 3 + c] += a[r * 3 + k] * b[k * 3 + c];
            return out;
        }

        private static double polynomial(double x) {
            double x2 = x * x, x4 = x2 * x2;
            return Math.clamp(15.5 * x4 * x2 - 40.14 * x4 * x + 31.96 * x4 - 6.868 * x2 * x + 0.4298 * x2 + 0.1191 * x - 0.00232, 0, 1);
        }
    }
}
