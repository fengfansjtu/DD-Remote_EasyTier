// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Shell-owned SurfaceControl composition for Remote Assist overlays on the physical display.
 *
 * Uses direct SurfaceFlinger layers without {@code WindowManager.addView} and without requiring
 * {@code SYSTEM_ALERT_WINDOW} on the app:
 * - {@code "edge"}: full-screen decorative rounded-corner edge glow (no input surface).
 * - {@code "island"}: container layer hosting the app's {@link SurfaceControlViewHost} capsule.
 * - {@code "consent"}: secure container layer hosting the app's {@link SurfaceControlViewHost} consent dialog.
 */
final class AssistShellSurface {
    private static final String TAG = "DDRemoteAssistSurface";
    private static final long MAIN_TIMEOUT_MS = 2_500L;
    private static final int SURFACE_FLAG_SKIP_SCREENSHOT = 0x40;

    static final String SLOT_ISLAND = "island";
    static final String SLOT_CONSENT = "consent";
    static final String SLOT_EDGE = "edge";

    private static final int CONSENT_LAYER = Integer.MAX_VALUE;
    private static final int ISLAND_LAYER = Integer.MAX_VALUE - 1;
    private static final int EDGE_LAYER = Integer.MAX_VALUE - 2;

    private static final Method DISPLAY_LAYER_STACK = findMethod(Display.class, "getLayerStack");
    private static final Method TX_SET_LAYER_STACK = findMethod(
            SurfaceControl.Transaction.class, "setLayerStack", SurfaceControl.class, int.class);
    private static final Method TX_SET_TRUSTED_OVERLAY = findMethod(
            SurfaceControl.Transaction.class, "setTrustedOverlay", SurfaceControl.class, boolean.class);
    private static final Method TX_SET_SKIP_SCREENSHOT = findMethod(
            SurfaceControl.Transaction.class, "setSkipScreenshot", SurfaceControl.class, boolean.class);
    private static final Method TX_SET_FLAGS = findMethod(
            SurfaceControl.Transaction.class, "setFlags", SurfaceControl.class, int.class, int.class);
    private static final Method BUILDER_SET_CONTAINER = findMethod(
            SurfaceControl.Builder.class, "setContainerLayer");
    private static final Method BUILDER_SET_SECURE = findMethod(
            SurfaceControl.Builder.class, "setSecure", boolean.class);

    interface Callback {
        void onIslandBoundsChanged(int[] bounds);
        void onExclusionStatus(boolean excluded, String method);
    }

    private final DisplayManager displayManager;
    private final Handler handler;
    private final Callback callback;
    private final Object lock = new Object();

    private final HostedSlot islandSlot = new HostedSlot("DDRemote Assist Island", ISLAND_LAYER, false);
    private final HostedSlot consentSlot = new HostedSlot("DDRemote Assist Consent", CONSENT_LAYER, true);

    private SurfaceControl edgeControl;
    private Surface edgeSurface;
    private int edgeWidth;
    private int edgeHeight;
    private AssistEdgePainter edgePainter;
    private boolean edgeVisible;
    private boolean edgeMotionEnabled;
    private float edgeDensity = 3f;
    private float[] edgeCornerRadii;
    private String edgeStyle = AssistEdgePainter.STYLE_CONTROL;
    private long edgeStartedAtMs;
    private final Runnable edgeFrameTask = this::animateEdgeFrame;

    AssistShellSurface(Context context, Handler handler, Callback callback) {
        this.displayManager = context.getSystemService(DisplayManager.class);
        this.handler = handler;
        this.callback = callback;
    }

    boolean update(String slot, Bundle args) {
        if (slot == null) return false;
        switch (slot) {
            case SLOT_ISLAND:
                return updateHosted(islandSlot, args, true);
            case SLOT_CONSENT:
                return updateHosted(consentSlot, args, false);
            case SLOT_EDGE:
                return updateEdge(args);
            default:
                return false;
        }
    }

    void dismissAll() {
        runOnMainSync(() -> {
            synchronized (lock) {
                releaseSlotLocked(consentSlot, false);
                releaseSlotLocked(islandSlot, true);
                edgeVisible = false;
                removeEdgeLocked();
            }
            return true;
        });
    }

    @SuppressWarnings("deprecation")
    private boolean updateHosted(HostedSlot slot, Bundle args, boolean reportBounds) {
        if (args == null) {
            return runOnMainSync(() -> {
                synchronized (lock) {
                    releaseSlotLocked(slot, reportBounds);
                }
                return true;
            });
        }
        boolean visible = args.getBoolean("visible", false);
        IBinder owner = args.getBinder("owner");
        SurfaceControlViewHost.SurfacePackage child = args.getParcelable("child");
        Rect bounds = args.getParcelable("bounds");
        if (!visible) {
            if (child != null) {
                try { child.release(); } catch (Throwable ignored) {}
            }
            return runOnMainSync(() -> {
                synchronized (lock) {
                    releaseSlotLocked(slot, reportBounds);
                }
                return true;
            });
        }
        try {
            return runOnMainSync(() -> {
                synchronized (lock) {
                    return applyHostedLocked(slot, owner, child, bounds, reportBounds);
                }
            });
        } finally {
            if (child != null) {
                try { child.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private boolean applyHostedLocked(
            HostedSlot slot,
            IBinder owner,
            SurfaceControlViewHost.SurfacePackage child,
            Rect bounds,
            boolean reportBounds
    ) {
        if (owner == null || !owner.isBinderAlive() || bounds == null || bounds.isEmpty()) {
            releaseSlotLocked(slot, reportBounds);
            return false;
        }
        Display display = defaultDisplay();
        if (display == null) {
            releaseSlotLocked(slot, reportBounds);
            return false;
        }
        int layerStack = resolveLayerStack(display);
        Rect clamped = clampBounds(bounds, screenMetrics(display));
        if (clamped.isEmpty()) {
            releaseSlotLocked(slot, reportBounds);
            return false;
        }

        // Fast position-only move when already hosted and caller omitted child package.
        if (child == null) {
            if (slot.parent == null || !slot.parent.isValid() || slot.owner != owner) {
                return false;
            }
            try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                tx.setPosition(slot.parent, clamped.left, clamped.top)
                        .setCrop(slot.parent, new Rect(0, 0, clamped.width(), clamped.height()))
                        .setVisibility(slot.parent, true)
                        .apply();
            } catch (Throwable t) {
                Log.w(TAG, "Position update failed for " + slot.name, t);
                return false;
            }
            if (reportBounds) {
                notifyBounds(clamped);
            }
            return true;
        }

        SurfaceControl content = child.getSurfaceControl();
        if (content == null || !content.isValid()) {
            return false;
        }

        if (slot.owner != null && slot.owner != owner) {
            releaseSlotLocked(slot, reportBounds);
        }
        if (slot.parent == null || !slot.parent.isValid()) {
            SurfaceControl created = buildContainerLayer(slot.name, slot.secure);
            if (created == null) {
                return false;
            }
            IBinder.DeathRecipient death = () -> handler.post(() -> {
                synchronized (lock) {
                    if (slot.owner == owner) {
                        releaseSlotLocked(slot, reportBounds);
                    }
                }
            });
            try {
                owner.linkToDeath(death, 0);
            } catch (Throwable gone) {
                try { created.release(); } catch (Throwable ignored) {}
                return false;
            }
            slot.parent = created;
            slot.owner = owner;
            slot.death = death;
        }

        String exclusionMethod;
        try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
            markTrustedOverlay(tx, slot.parent);
            bindLayerStack(tx, slot.parent, layerStack);
            exclusionMethod = applySkipScreenshot(tx, slot.parent);
            tx.setCrop(slot.parent, new Rect(0, 0, clamped.width(), clamped.height()))
                    .setPosition(slot.parent, clamped.left, clamped.top)
                    .setLayer(slot.parent, slot.layer)
                    .reparent(content, slot.parent)
                    .setPosition(content, 0, 0)
                    .setVisibility(content, true)
                    .setVisibility(slot.parent, true)
                    .apply();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to present " + slot.name, t);
            releaseSlotLocked(slot, reportBounds);
            return false;
        }

        if (reportBounds) {
            notifyBounds(clamped);
            if (callback != null) {
                callback.onExclusionStatus(exclusionMethod != null,
                        exclusionMethod != null ? exclusionMethod : "surface_visible");
            }
        }
        return true;
    }

    private void releaseSlotLocked(HostedSlot slot, boolean reportBounds) {
        if (slot.owner != null && slot.death != null) {
            try { slot.owner.unlinkToDeath(slot.death, 0); } catch (Throwable ignored) {}
        }
        slot.owner = null;
        slot.death = null;
        SurfaceControl doomed = slot.parent;
        slot.parent = null;
        if (doomed != null) {
            try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                tx.setVisibility(doomed, false).reparent(doomed, null).apply();
            } catch (Throwable ignored) {
            } finally {
                try { doomed.release(); } catch (Throwable ignored) {}
            }
        }
        if (reportBounds) {
            notifyBounds(null);
        }
    }

    // ---- Full-screen decorative rounded edge glow ----

    private boolean updateEdge(Bundle args) {
        boolean visible = args != null && args.getBoolean("visible", false);
        float density = args != null ? args.getFloat("density", 3f) : 3f;
        float[] corners = args != null ? args.getFloatArray("corners") : null;
        boolean motion = args == null || args.getBoolean("motion", true);
        String style = args != null ? args.getString("style", AssistEdgePainter.STYLE_CONTROL) : AssistEdgePainter.STYLE_CONTROL;

        return runOnMainSync(() -> {
            synchronized (lock) {
                if (!visible) {
                    edgeVisible = false;
                    removeEdgeLocked();
                    return true;
                }
                float[] safeCorners = AssistEdgePainter.sanitizeRadii(corners);
                boolean geometryChanged = edgeDensity != density || !Arrays.equals(edgeCornerRadii, safeCorners);
                boolean wasVisible = edgeVisible;
                edgeVisible = true;
                edgeMotionEnabled = motion;
                edgeDensity = (Float.isFinite(density) && density > 0f) ? density : 3f;
                edgeCornerRadii = safeCorners;
                edgeStyle = style != null ? style : AssistEdgePainter.STYLE_CONTROL;
                if (!wasVisible) {
                    edgeStartedAtMs = SystemClock.uptimeMillis();
                }
                if (geometryChanged) {
                    removeEdgeLocked();
                } else if (edgePainter != null) {
                    edgePainter.setStyle(edgeStyle);
                }
                return applyEdgeLocked();
            }
        });
    }

    private boolean applyEdgeLocked() {
        handler.removeCallbacks(edgeFrameTask);
        if (!edgeVisible) {
            removeEdgeLocked();
            return true;
        }
        Display display = defaultDisplay();
        if (display == null) {
            removeEdgeLocked();
            return false;
        }
        DisplayMetrics metrics = screenMetrics(display);
        int w = metrics.widthPixels;
        int h = metrics.heightPixels;
        if (w <= 0 || h <= 0) return false;

        if (edgeControl == null || !edgeControl.isValid() || edgeWidth != w || edgeHeight != h) {
            removeEdgeLocked();
            try {
                edgeControl = new SurfaceControl.Builder()
                        .setName("DDRemote Assist Edge Glow")
                        .setBufferSize(w, h)
                        .setFormat(PixelFormat.RGBA_8888)
                        .setOpaque(false)
                        .setHidden(true)
                        .build();
                edgeSurface = new Surface(edgeControl);
                edgeWidth = w;
                edgeHeight = h;
                edgePainter = new AssistEdgePainter(edgeDensity);
                edgePainter.resize(w, h, edgeCornerRadii, edgeStyle);

                try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                    markTrustedOverlay(tx, edgeControl);
                    bindLayerStack(tx, edgeControl, resolveLayerStack(display));
                    applySkipScreenshot(tx, edgeControl);
                    tx.setCrop(edgeControl, new Rect(0, 0, w, h))
                            .setPosition(edgeControl, 0, 0)
                            .setLayer(edgeControl, EDGE_LAYER)
                            .setVisibility(edgeControl, true)
                            .apply();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to create assist edge glow layer", t);
                removeEdgeLocked();
                return false;
            }
        }

        drawEdgeFrameLocked();
        if (edgeMotionEnabled) {
            handler.postDelayed(edgeFrameTask, AssistEdgePainter.FRAME_INTERVAL_MS);
        }
        return true;
    }

    private void animateEdgeFrame() {
        synchronized (lock) {
            if (!edgeVisible || edgeControl == null || edgeSurface == null) return;
            try {
                applyEdgeLocked();
            } catch (Throwable t) {
                Log.w(TAG, "Edge glow frame failed", t);
                removeEdgeLocked();
            }
        }
    }

    private void drawEdgeFrameLocked() {
        if (edgeSurface == null || !edgeSurface.isValid() || edgePainter == null) return;
        Canvas canvas = null;
        try {
            canvas = edgeSurface.lockCanvas(null);
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            long elapsed = Math.max(0L, SystemClock.uptimeMillis() - edgeStartedAtMs);
            float phase = edgeMotionEnabled
                    ? (elapsed % AssistEdgePainter.CYCLE_MS) / (float) AssistEdgePainter.CYCLE_MS
                    : 0f;
            float opacity = edgeMotionEnabled
                    ? Math.min(1f, elapsed / (float) AssistEdgePainter.FADE_IN_MS)
                    : 1f;
            edgePainter.draw(canvas, phase, opacity);
        } finally {
            if (canvas != null) {
                try { edgeSurface.unlockCanvasAndPost(canvas); } catch (Throwable ignored) {}
            }
        }
    }

    private void removeEdgeLocked() {
        handler.removeCallbacks(edgeFrameTask);
        if (edgeControl != null) {
            try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                tx.setVisibility(edgeControl, false).reparent(edgeControl, null).apply();
            } catch (Throwable ignored) {}
        }
        if (edgeSurface != null) {
            try { edgeSurface.release(); } catch (Throwable ignored) {}
            edgeSurface = null;
        }
        if (edgeControl != null) {
            try { edgeControl.release(); } catch (Throwable ignored) {}
            edgeControl = null;
        }
        edgePainter = null;
        edgeWidth = 0;
        edgeHeight = 0;
    }

    // ---- Helpers ----

    private void notifyBounds(Rect rect) {
        if (callback == null) return;
        int[] arr = (rect == null || rect.isEmpty())
                ? new int[]{0, 0, 0, 0}
                : new int[]{rect.left, rect.top, rect.right, rect.bottom};
        callback.onIslandBoundsChanged(arr);
    }

    private Display defaultDisplay() {
        return displayManager != null ? displayManager.getDisplay(Display.DEFAULT_DISPLAY) : null;
    }

    @SuppressWarnings("deprecation")
    private static DisplayMetrics screenMetrics(Display display) {
        DisplayMetrics m = new DisplayMetrics();
        display.getRealMetrics(m);
        return m;
    }

    static Rect clampBounds(Rect bounds, DisplayMetrics metrics) {
        int sw = Math.max(1, metrics.widthPixels);
        int sh = Math.max(1, metrics.heightPixels);
        int w = Math.max(1, Math.min(bounds.width(), sw));
        int h = Math.max(1, Math.min(bounds.height(), sh));
        int left = Math.max(0, Math.min(bounds.left, sw - w));
        int top = Math.max(0, Math.min(bounds.top, sh - h));
        return new Rect(left, top, left + w, top + h);
    }

    private static SurfaceControl buildContainerLayer(String name, boolean secure) {
        try {
            SurfaceControl.Builder builder = new SurfaceControl.Builder()
                    .setName(name)
                    .setHidden(true);
            if (BUILDER_SET_CONTAINER != null) {
                BUILDER_SET_CONTAINER.invoke(builder);
            } else {
                builder.setBufferSize(1, 1).setFormat(PixelFormat.RGBA_8888).setOpaque(false);
            }
            if (secure && BUILDER_SET_SECURE != null) {
                try { BUILDER_SET_SECURE.invoke(builder, true); } catch (Throwable ignored) {}
            }
            return builder.build();
        } catch (Throwable t) {
            Log.w(TAG, "Failed to build container layer " + name, t);
            return null;
        }
    }

    private static int resolveLayerStack(Display display) {
        if (DISPLAY_LAYER_STACK != null) {
            try {
                Object val = DISPLAY_LAYER_STACK.invoke(display);
                if (val instanceof Integer) return (Integer) val;
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    private static void bindLayerStack(SurfaceControl.Transaction tx, SurfaceControl control, int layerStack) {
        if (TX_SET_LAYER_STACK == null) return;
        try {
            TX_SET_LAYER_STACK.invoke(tx, control, layerStack);
        } catch (Throwable t) {
            Log.w(TAG, "setLayerStack unavailable", t);
        }
    }

    private static void markTrustedOverlay(SurfaceControl.Transaction tx, SurfaceControl control) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || TX_SET_TRUSTED_OVERLAY == null) return;
        try {
            TX_SET_TRUSTED_OVERLAY.invoke(tx, control, true);
        } catch (Throwable t) {
            Log.w(TAG, "setTrustedOverlay unavailable", t);
        }
    }

    private static String applySkipScreenshot(SurfaceControl.Transaction tx, SurfaceControl control) {
        if (TX_SET_SKIP_SCREENSHOT != null) {
            try {
                TX_SET_SKIP_SCREENSHOT.invoke(tx, control, true);
                return "surface_skip_screenshot";
            } catch (Throwable ignored) {}
        }
        if (TX_SET_FLAGS != null) {
            try {
                TX_SET_FLAGS.invoke(tx, control, SURFACE_FLAG_SKIP_SCREENSHOT, SURFACE_FLAG_SKIP_SCREENSHOT);
                return "surface_skip_flag";
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private boolean runOnMainSync(java.util.concurrent.Callable<Boolean> action) {
        try {
            if (Looper.myLooper() == handler.getLooper()) {
                return Boolean.TRUE.equals(action.call());
            }
            FutureTask<Boolean> task = new FutureTask<>(action);
            if (!handler.post(task)) return false;
            return Boolean.TRUE.equals(task.get(MAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS));
        } catch (Throwable t) {
            Log.w(TAG, "Main thread surface call failed", t);
            return false;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            try {
                return cls.getMethod(name, params);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    private static final class HostedSlot {
        final String name;
        final int layer;
        final boolean secure;
        SurfaceControl parent;
        IBinder owner;
        IBinder.DeathRecipient death;

        HostedSlot(String name, int layer, boolean secure) {
            this.name = name;
            this.layer = layer;
            this.secure = secure;
        }
    }
}
