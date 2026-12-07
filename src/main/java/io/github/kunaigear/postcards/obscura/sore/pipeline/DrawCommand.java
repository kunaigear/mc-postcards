/*
 * Derived from Camera Obscura 2.1.4+26.3 by tomalbrc (https://github.com/tomalbrc/camera-obscura).
 * Copyright (c) 2026 tomalbrc. Modified for Postcards by kunaigear, November 2026.
 * Licensed under the GNU Affero General Public License, version 3: see LICENSE in the repository root.
 */
package io.github.kunaigear.postcards.obscura.sore.pipeline;

import io.github.kunaigear.postcards.obscura.sore.model.Model;
import io.github.kunaigear.postcards.obscura.util.Constants;
import it.unimi.dsi.fastutil.ints.IntList;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4d;
import org.joml.Matrix4dc;
import org.joml.Vector3d;

public final class DrawCommand {
    private final RenderType renderType;
    private final Model model;
    private final @Nullable Matrix4dc transform;
    private final IntList tints;
    private final int x, y, z;

    public DrawCommand(RenderType renderType, Model model, Matrix4dc transform, IntList tints) {
        this(renderType, model, transform, tints, 0, 0, 0);
    }

    public DrawCommand(RenderType renderType, Model model, Matrix4dc transform) {
        this(renderType, model, transform, IntList.of());
    }

    public DrawCommand(RenderType renderType, Model model) {
        this(renderType, model, Constants.ZERO_MATRIX);
    }

    private DrawCommand(RenderType renderType, Model model, @Nullable Matrix4dc transform, IntList tints, int x, int y, int z) {
        this.renderType = renderType;
        this.model = model;
        this.transform = transform;
        this.tints = tints;
        this.x = x;
        this.y = y;
        this.z = z;
    }

    /**
     * A model placed at a block, whose transform is made when it's drawn: a matrix for each of the half a million
     * blocks a render can show would take 75 MB.
     */
    public static DrawCommand atBlock(RenderType renderType, Model model, int x, int y, int z, IntList tints) {
        return new DrawCommand(renderType, model, null, tints, x, y, z);
    }

    public RenderType renderType() {
        return renderType;
    }

    public Model model() {
        return model;
    }

    public Matrix4dc transform() {
        return transform != null ? transform : new Matrix4d().translation(x, y, z);
    }

    public IntList tints() {
        return tints;
    }

    public Vector3d worldPosition() {
        if (transform == null) return new Vector3d(x, y, z);
        Vector3d pos = new Vector3d();
        transform.getTranslation(pos);
        return pos;
    }
}
