// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.SweepGradient;

/**
 * Renders a smooth, rounded-corner edge glow around the physical display during Remote Assist.
 * Draws onto a decorative-only shell SurfaceControl layer with no input channel.
 */
public final class AssistEdgePainter {
    public static final long CYCLE_MS = 16_000L;
    public static final long FRAME_INTERVAL_MS = 33L;
    public static final long FADE_IN_MS = 650L;

    static final String STYLE_CONTROL = "control";
    static final String STYLE_VIEW_ONLY = "view_only";
    static final String STYLE_PAUSED = "paused";

    private final Paint haloPaint;
    private final Paint weavePaint;
    private final Paint corePaint;
    private final Path edgePath = new Path();
    private final Matrix gradientMatrix = new Matrix();
    private SweepGradient primary;
    private SweepGradient secondary;
    private float centerX;
    private float centerY;
    private String style = STYLE_CONTROL;

    public AssistEdgePainter(float density) {
        float safeDensity = Float.isFinite(density) && density > 0f ? density : 3f;
        haloPaint = stroke(safeDensity, 9f, 9f);
        weavePaint = stroke(safeDensity, 5.5f, 5.5f);
        corePaint = stroke(safeDensity, 2.75f, 2f);
    }

    private static Paint stroke(float density, float widthDp, float blurDp) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(density * widthDp);
        paint.setMaskFilter(new BlurMaskFilter(Math.max(1f, density * blurDp), BlurMaskFilter.Blur.NORMAL));
        return paint;
    }

    public void resize(int width, int height, float[] cornerRadii, String nextStyle) {
        centerX = width / 2f;
        centerY = height / 2f;
        style = nextStyle != null ? nextStyle : STYLE_CONTROL;
        int[][] palettes = palettesFor(style);
        primary = new SweepGradient(centerX, centerY, palettes[0], null);
        secondary = new SweepGradient(centerX, centerY, palettes[1], null);
        edgePath.reset();
        float[] radii = sanitizeRadii(cornerRadii);
        edgePath.addRoundRect(new RectF(0f, 0f, width, height), radii, Path.Direction.CW);
    }

    public void setStyle(String nextStyle) {
        String resolved = nextStyle != null ? nextStyle : STYLE_CONTROL;
        if (resolved.equals(style) && primary != null) return;
        style = resolved;
        if (centerX > 0f && centerY > 0f) {
            int[][] palettes = palettesFor(style);
            primary = new SweepGradient(centerX, centerY, palettes[0], null);
            secondary = new SweepGradient(centerX, centerY, palettes[1], null);
        }
    }

    public void draw(Canvas canvas, float phase, float opacity) {
        if (primary == null || secondary == null) return;
        float breath = 0.84f + 0.16f * (float) Math.sin(phase * 6f * Math.PI);
        float intensity = STYLE_PAUSED.equals(style) ? 0.68f : 1f;
        float alpha = Math.max(0f, Math.min(1f, opacity)) * breath * intensity;

        gradientMatrix.setRotate(phase * 720f, centerX, centerY);
        primary.setLocalMatrix(gradientMatrix);
        haloPaint.setShader(primary);
        haloPaint.setAlpha((int) (255 * 0.44f * alpha));
        canvas.drawPath(edgePath, haloPaint);

        gradientMatrix.setRotate(-phase * 360f, centerX, centerY);
        secondary.setLocalMatrix(gradientMatrix);
        weavePaint.setShader(secondary);
        weavePaint.setAlpha((int) (255 * 0.36f * alpha));
        canvas.drawPath(edgePath, weavePaint);

        corePaint.setShader(primary);
        corePaint.setAlpha((int) (255 * 0.82f * alpha));
        canvas.drawPath(edgePath, corePaint);
    }

    static int[][] palettesFor(String style) {
        if (STYLE_PAUSED.equals(style)) {
            return new int[][]{
                    {0xFFF59E0B, 0xFFFBBF24, 0xFFF97316, 0xFFF59E0B},
                    {0xFFFBBF24, 0xFFF59E0B, 0xFFFDE047, 0xFFFBBF24}
            };
        }
        if (STYLE_VIEW_ONLY.equals(style)) {
            return new int[][]{
                    {0xFF38BDF8, 0xFF3B82F6, 0xFF6366F1, 0xFF22D3EE, 0xFF38BDF8},
                    {0xFF6366F1, 0xFF38BDF8, 0xFF7DD3FC, 0xFF3B82F6, 0xFF6366F1}
            };
        }
        return new int[][]{
                {0xFF5AC8FA, 0xFF7B6CF6, 0xFFFF5E9C, 0xFFFF9F5A, 0xFF5AC8FA},
                {0xFFFF5E9C, 0xFF5AC8FA, 0xFF8B7CFF, 0xFFFF7AB8, 0xFFFF5E9C}
        };
    }

    static float[] sanitizeRadii(float[] raw) {
        if (raw == null || raw.length != 8) {
            return new float[]{96f, 96f, 96f, 96f, 96f, 96f, 96f, 96f};
        }
        float[] copy = new float[8];
        for (int i = 0; i < 8; i++) {
            float v = raw[i];
            copy[i] = (Float.isFinite(v) && v >= 0f) ? v : 0f;
        }
        return copy;
    }
}
