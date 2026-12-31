// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Shell-identity physical display mirror and input controller for Remote Assist.
 * Kept strictly separate from {@link VirtualDisplayController} so virtual-display isolation
 * invariants are never weakened.
 *
 * Security invariants enforced at the engine layer:
 * - Physical mirroring is created WITHOUT VIRTUAL_DISPLAY_FLAG_SECURE so Android FLAG_SECURE
 *   windows stay protected.
 * - Zero frames are forwarded while the screen is locked or assist is inactive.
 * - Remote input requires explicit allowControl && !paused, respects local owner touch priority,
 *   and refuses coordinates inside the Dynamic Island overlay bounds or while a protected consent
 *   surface is in the foreground.
 */
final class PhysicalDisplayController {
    private static final String TAG = "RemoteAssistDisplay";
    private static final String MIRROR_NAME = "DD-Remote Assist";
    private static final long MAX_PIXELS = 4_700_000L;
    private static final int MIN_SIDE = 360;
    private static final long OWNER_TOUCH_PRIORITY_MS = 1_500L;
    private static final long OWNER_TOUCH_NOTIFY_COOLDOWN_MS = 600L;
    private static final int OVERLAY_MARGIN_PX = 12;
    private static final int INJECT_ASYNC = 0;
    private static final int INJECT_WAIT = 2;
    private static final long STREAM_MIN_INTERVAL_MS = 33L;
    private static final int STREAM_JPEG_QUALITY = 72;
    static final int MAX_POINTERS = 10;

    private static final String HOST_PACKAGE_PREFIX = EngineMain.PACKAGE + "/";

    interface Listener {
        void onFrame(long frameAtMs, byte[] jpeg);
        void onH264Config(int streamId, String codec, int width, int height, int displayWidth, int displayHeight);
        void onH264Packet(int streamId, long ptsUs, int flags, byte[] data);
        void onDisplayChanged(int width, int height, int density, int rotation);
        void onOwnerTouch(boolean active);
        void onScreenLocked();
    }

    private final Context context;
    private volatile Listener listener;

    private VirtualDisplay mirrorDisplay;
    private IBinder surfaceControlDisplay;
    private ImageReader reader;
    private volatile SurfaceTee surfaceTee;
    private H264Encoder h264Encoder;
    private HandlerThread frameThread;
    private volatile FrameLeaseStore<CapturedFrame> frames = new FrameLeaseStore<>(() -> {}, err -> {});
    private final ExecutorService streamExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "assist-stream-encode");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean streamEncoding = new AtomicBoolean(false);
    private DisplayManager.DisplayListener displayListener;

    private volatile boolean active;
    private volatile boolean allowControl;
    private volatile boolean paused;
    private volatile int width;
    private volatile int height;
    private volatile int density = 320;
    private volatile int rotation;
    private volatile int realWidth;
    private volatile int realHeight;
    private volatile long latestFrameAtMs;
    private volatile boolean streamEnabled;
    private volatile boolean h264StreamEnabled;
    private volatile int h264StreamId = 10000;
    private volatile String h264CodecString = "avc1.42E01F";
    private volatile int streamFps = 60;
    private volatile int streamBitRate = 0;
    private volatile int streamScalePermille = 800;
    private volatile int encodedWidth;
    private volatile int encodedHeight;
    private volatile String captureBackend = "none";
    private volatile String lastError = "";

    // Dynamic Island screen bounds in physical display coordinates (updated by host app).
    private volatile int excludeLeft;
    private volatile int excludeTop;
    private volatile int excludeRight;
    private volatile int excludeBottom;

    // Owner touch priority tracking.
    private volatile long ownerTouchUntilUptimeMs;
    private volatile long lastOwnerTouchNotifyMs;
    private volatile boolean injectingRemote;
    private volatile long lastRemoteInjectUptimeMs;
    private final Object inputLock = new Object();
    private boolean pointerDown;
    private int lastPointerX;
    private int lastPointerY;
    private long activeTouchDownUptimeMs;
    private long touchClockOffsetMs;
    private long lastTouchEventUptimeMs;

    private static volatile Object cachedInputManager;
    private static volatile Method cachedInjectTwoArg;
    private static volatile Method cachedSetDisplayId;

    PhysicalDisplayController(Context context) {
        this.context = context;
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    boolean isActive() { return active; }
    boolean isControlAllowed() { return allowControl; }
    boolean isPaused() { return paused; }
    int getWidth() { return width; }
    int getHeight() { return height; }
    int getDensity() { return density; }
    int getRotation() { return rotation; }
    String getCaptureBackend() { return captureBackend; }
    String getLastError() { return lastError; }
    int streamId() { return h264StreamId; }
    boolean isH264Active() { return h264Encoder != null && h264StreamEnabled; }
    String getH264CodecString() { return h264Encoder != null ? h264Encoder.getCodecString() : h264CodecString; }

    int streamWidth() {
        int scaled = Math.max(MIN_SIDE, Math.round(width * (streamScalePermille / 1000f)));
        return Math.min(width, scaled) & ~1;
    }

    int streamHeight() {
        int scaled = Math.max(MIN_SIDE, Math.round(height * (streamScalePermille / 1000f)));
        return Math.min(height, scaled) & ~1;
    }

    synchronized boolean start(boolean allowControl) {
        this.allowControl = allowControl;
        this.paused = false;
        this.lastError = "";
        if (!isScreenInteractiveAndUnlocked()) {
            return fail("screen_locked");
        }
        if (active) {
            return true;
        }
        if (!openMirrorPipeline()) {
            return false;
        }
        registerDisplayListener();
        active = true;
        return true;
    }

    synchronized void stop() {
        active = false;
        allowControl = false;
        paused = false;
        streamEnabled = false;
        h264StreamEnabled = false;
        excludeLeft = excludeTop = excludeRight = excludeBottom = 0;
        ownerTouchUntilUptimeMs = 0L;
        synchronized (inputLock) {
            resetStuckPointerLocked();
        }
        unregisterDisplayListener();
        releaseMirrorPipeline();
    }

    synchronized void configure(Boolean allowControl, Boolean paused, int[] overlayBounds) {
        if (allowControl != null) this.allowControl = allowControl;
        if (paused != null) this.paused = paused;
        if (!this.allowControl || this.paused) {
            synchronized (inputLock) {
                resetStuckPointerLocked();
            }
        }
        if (overlayBounds != null && overlayBounds.length == 4) {
            excludeLeft = overlayBounds[0];
            excludeTop = overlayBounds[1];
            excludeRight = overlayBounds[2];
            excludeBottom = overlayBounds[3];
        }
    }

    void noteOwnerTouch(boolean hardware) {
        long now = SystemClock.uptimeMillis();
        // Ignore echoes from our own injected remote input events unless confirmed as hardware input.
        if (!hardware && (injectingRemote || now - lastRemoteInjectUptimeMs < 250L)) return;
        ownerTouchUntilUptimeMs = now + OWNER_TOUCH_PRIORITY_MS;
        synchronized (inputLock) {
            resetStuckPointerLocked();
        }
        notifyOwnerTouchThrottled(now);
    }

    private void notifyOwnerTouchThrottled(long now) {
        if (now - lastOwnerTouchNotifyMs < OWNER_TOUCH_NOTIFY_COOLDOWN_MS) return;
        lastOwnerTouchNotifyMs = now;
        Listener l = listener;
        if (l != null && active) l.onOwnerTouch(true);
    }

    synchronized void setStreamQuality(int fps, int bitrate, int scalePermille) {
        int nextFps = Math.max(5, Math.min(fps, 60));
        int nextScale = Math.max(300, Math.min(scalePermille, 1000));
        int nextBitrate = bitrate > 0 ? Math.max(300_000, Math.min(bitrate, 16_000_000)) : 0;
        boolean scaleChanged = nextScale != streamScalePermille;
        streamFps = nextFps;
        streamBitRate = nextBitrate;
        streamScalePermille = nextScale;
        if (surfaceTee != null) {
            surfaceTee.setMaxFps(nextFps);
        }
        if (h264Encoder != null) {
            if (scaleChanged) {
                boolean wasJpeg = streamEnabled;
                boolean wasH264 = h264StreamEnabled;
                setStreamConfig(wasJpeg, false);
                setStreamConfig(wasJpeg, wasH264);
            } else if (nextBitrate > 0) {
                h264Encoder.setBitRate(nextBitrate);
            }
        }
    }

    synchronized void setStreamConfig(boolean jpegEnabled, boolean h264Enabled) {
        this.streamEnabled = jpegEnabled;
        this.h264StreamEnabled = h264Enabled;
        if (!active || surfaceTee == null) return;
        if (h264Enabled && h264Encoder == null) {
            try {
                int streamId = ++h264StreamId;
                int[] aligned = H264Encoder.alignDimensions(streamWidth(), streamHeight());
                int encW = aligned[0];
                int encH = aligned[1];
                int initBitRate = streamBitRate > 0 ? streamBitRate : bitRateFor(encW, encH);
                H264Encoder enc = new H264Encoder(encW, encH, initBitRate, 60, new H264Encoder.PacketListener() {
                    private String announcedCodec;

                    @Override
                    public void onConfig(String codecString, int w, int h) {
                        if (streamId != h264StreamId) return;
                        if (codecString.equals(announcedCodec)) return;
                        announcedCodec = codecString;
                        h264CodecString = codecString;
                        Listener l = listener;
                        if (l != null && h264StreamEnabled && active) {
                            l.onH264Config(streamId, codecString, w, h, width, height);
                        }
                    }

                    @Override
                    public void onPacket(long ptsUs, int flags, byte[] annexB) {
                        Listener l = listener;
                        if (l == null || !h264StreamEnabled || !active || streamId != h264StreamId) return;
                        if (annexB.length > 512 * 1024) {
                            onH264DeliveryTooLarge();
                            return;
                        }
                        if (isCapturePermitted()) {
                            l.onH264Packet(streamId, ptsUs, flags, annexB);
                        }
                    }

                    @Override
                    public void onError(Throwable error) {
                        handleH264EncoderError(streamId, error);
                    }
                });
                surfaceTee.setMaxFps(streamFps);
                surfaceTee.setH264Size(encW, encH);
                if (surfaceTee.setH264Target(enc.getInputSurface())) {
                    h264Encoder = enc;
                    encodedWidth = encW;
                    encodedHeight = encH;
                } else {
                    try { enc.close(); } catch (Throwable ignored) {}
                    h264Encoder = null;
                    encodedWidth = 0;
                    encodedHeight = 0;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Assist H.264 encoder unavailable, keeping JPEG stream", t);
                h264Encoder = null;
                encodedWidth = 0;
                encodedHeight = 0;
            }
        }
        if (!h264Enabled && h264Encoder != null) {
            surfaceTee.setH264Target(null);
            try { h264Encoder.close(); } catch (Throwable ignored) {}
            h264Encoder = null;
            encodedWidth = 0;
            encodedHeight = 0;
        }
        surfaceTee.setJpegContinuous(jpegEnabled || h264Encoder == null);
        if (h264Enabled && h264Encoder != null) {
            h264Encoder.requestSyncFrame();
            surfaceTee.requestH264KeyframeDraw();
        }
        if ((jpegEnabled || h264Encoder == null) && hasFrame()) {
            scheduleStreamPush();
        }
    }

    private synchronized void handleH264EncoderError(int failedStreamId, Throwable error) {
        if (failedStreamId != h264StreamId || h264Encoder == null) return;
        Log.w(TAG, "Assist H.264 encoder failed, falling back to JPEG", error);
        H264Encoder dead = h264Encoder;
        h264Encoder = null;
        h264CodecString = "";
        if (surfaceTee != null) {
            surfaceTee.setH264Target(null);
            surfaceTee.setJpegContinuous(true);
        }
        try { dead.close(); } catch (Throwable ignored) {}
        if (streamEnabled && hasFrame()) scheduleStreamPush();
    }

    synchronized void onH264DeliveryTooLarge() {
        H264Encoder enc = h264Encoder;
        if (enc == null) return;
        int current = streamBitRate > 0 ? streamBitRate : bitRateFor(streamWidth(), streamHeight());
        int reduced = Math.max(600_000, (int) (current * 0.65));
        if (reduced < current) {
            streamBitRate = reduced;
            enc.setBitRate(reduced);
        }
        requestKeyFrame();
    }

    synchronized void requestKeyFrame() {
        if (h264Encoder != null) {
            h264Encoder.requestSyncFrame();
            if (surfaceTee != null) surfaceTee.requestH264KeyframeDraw();
        }
        if (surfaceTee != null) surfaceTee.requestJpegSnapshot();
    }

    Bundle capturePreviewFrame() {
        if (!active || !isCapturePermitted()) return null;
        if (surfaceTee != null) surfaceTee.requestJpegSnapshot();
        try (FrameLeaseStore.Lease<CapturedFrame> lease = frames.acquire()) {
            if (lease == null) return null;
            CapturedFrame f = lease.value();
            byte[] jpeg = f.jpeg(Math.min(width, 960), STREAM_JPEG_QUALITY);
            if (jpeg == null) return null;
            Bundle out = new Bundle();
            out.putByteArray("jpeg", jpeg);
            out.putLong("frameAtMs", f.atMs);
            return out;
        }
    }

    private boolean hasFrame() {
        try (FrameLeaseStore.Lease<CapturedFrame> lease = frames.acquire()) {
            return lease != null;
        }
    }

    private long lastStreamPushMs;

    private void scheduleStreamPush() {
        if (!streamEnabled || !active || !streamEncoding.compareAndSet(false, true)) return;
        streamExecutor.execute(() -> {
            try {
                if (!streamEnabled || !active || !isCapturePermitted()) return;
                long now = SystemClock.uptimeMillis();
                long wait = STREAM_MIN_INTERVAL_MS - (now - lastStreamPushMs);
                if (wait > 0) SystemClock.sleep(wait);
                try (FrameLeaseStore.Lease<CapturedFrame> lease = frames.acquire()) {
                    if (lease == null) return;
                    CapturedFrame f = lease.value();
                    byte[] jpeg = f.jpeg(Math.min(width, 960), STREAM_JPEG_QUALITY);
                    Listener l = listener;
                    if (jpeg != null && l != null && streamEnabled && active && isCapturePermitted()) {
                        lastStreamPushMs = SystemClock.uptimeMillis();
                        l.onFrame(f.atMs, jpeg);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                streamEncoding.set(false);
            }
        });
    }

    private boolean openMirrorPipeline() {
        releaseMirrorPipeline();
        int[] dims = readPhysicalDisplayMetrics();
        realWidth = dims[0];
        realHeight = dims[1];
        width = dims[2];
        height = dims[3];
        density = dims[4];
        rotation = dims[5];

        try {
            frameThread = new HandlerThread("AssistDisplayFrames");
            frameThread.start();
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
            frames = new FrameLeaseStore<>(reader::close, err -> Log.w(TAG, "assist frame close failed", err));
            listenForFrames(reader, frames, frameThread);
            Surface targetSurface = reader.getSurface();
            try {
                surfaceTee = new SurfaceTee(width, height, targetSurface, this::isCapturePermitted);
                targetSurface = surfaceTee.getInputSurface();
            } catch (Throwable teeError) {
                Log.w(TAG, "Assist SurfaceTee unavailable, using direct ImageReader", teeError);
            }

            if (tryCreateDisplayManagerMirror(targetSurface)) {
                Log.i(TAG, "Assist mirror started via " + captureBackend + " (" + width + "x" + height + " rot=" + rotation + ")");
                return true;
            }
            if (tryCreateSurfaceControlMirror(targetSurface)) {
                captureBackend = "surface_control_mirror";
                Log.i(TAG, "Assist mirror started via surface_control_mirror (" + width + "x" + height + " rot=" + rotation + ")");
                return true;
            }
            releaseMirrorPipeline();
            return fail("mirror_unavailable");
        } catch (Throwable error) {
            releaseMirrorPipeline();
            return fail(error.getClass().getSimpleName() + ": " + safeMessage(error));
        }
    }

    private boolean tryCreateDisplayManagerMirror(Surface surface) {
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return false;

        // Path 1 (Android 14–16+): VirtualDisplayConfig.Builder.setDisplayIdToMirror(DEFAULT_DISPLAY).
        // Calling plain DisplayManager.createVirtualDisplay(..., AUTO_MIRROR) without displayIdToMirror
        // creates an empty non-mirroring display on Android 14+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                Class<?> builderCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
                Object builder = builderCls.getConstructor(String.class, int.class, int.class, int.class)
                        .newInstance(MIRROR_NAME, width, height, density);
                builderCls.getMethod("setSurface", Surface.class).invoke(builder, surface);
                builderCls.getMethod("setFlags", int.class).invoke(builder, PlatformCompat.physicalMirrorFlags());
                Method setMirror = builderCls.getMethod("setDisplayIdToMirror", int.class);
                setMirror.invoke(builder, Display.DEFAULT_DISPLAY);
                Object config = builderCls.getMethod("build").invoke(builder);
                Method createCfg = DisplayManager.class.getMethod("createVirtualDisplay",
                        Class.forName("android.hardware.display.VirtualDisplayConfig"));
                VirtualDisplay created = (VirtualDisplay) createCfg.invoke(dm, config);
                if (created != null && created.getDisplay() != null) {
                    mirrorDisplay = created;
                    captureBackend = "display_manager_config_mirror";
                    return true;
                }
                if (created != null) {
                    try { created.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable error) {
                Log.w(TAG, "VirtualDisplayConfig mirror unavailable: " + safeMessage(error));
            }
        }

        // Path 2 (Android 14–16+): hidden DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface).
        try {
            Method create5 = DisplayManager.class.getMethod(
                    "createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
            Object target = java.lang.reflect.Modifier.isStatic(create5.getModifiers()) ? null : dm;
            VirtualDisplay created = (VirtualDisplay) create5.invoke(
                    target, MIRROR_NAME, width, height, Display.DEFAULT_DISPLAY, surface);
            if (created != null && created.getDisplay() != null) {
                mirrorDisplay = created;
                captureBackend = "display_manager_5arg_mirror";
                return true;
            }
            if (created != null) {
                try { created.release(); } catch (Throwable ignored) {}
            }
        } catch (Throwable error) {
            Log.w(TAG, "DisplayManager 5-arg mirror unavailable: " + safeMessage(error));
        }

        // Path 3 (Android 13): SurfaceControl.createDisplay mirrors layerStack 0 directly; prefer it over
        // legacy DisplayManager.createVirtualDisplay on API 33 and fall back to legacy only if needed.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false;
        }
        return false;
    }

    private boolean tryCreateSurfaceControlMirror(Surface surface) {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            // secure = false so FLAG_SECURE windows remain protected by Android's compositor.
            Method createDisplay = sc.getMethod("createDisplay", String.class, boolean.class);
            IBinder token = (IBinder) createDisplay.invoke(null, MIRROR_NAME, false);
            if (token == null) return false;
            Method openTx = sc.getMethod("openTransaction");
            Method closeTx = sc.getMethod("closeTransaction");
            Method setSurface = sc.getMethod("setDisplaySurface", IBinder.class, Surface.class);
            Method setLayerStack = sc.getMethod("setDisplayLayerStack", IBinder.class, int.class);
            Method setProjection = sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class);

            openTx.invoke(null);
            try {
                setSurface.invoke(null, token, surface);
                setLayerStack.invoke(null, token, 0);
                setProjection.invoke(null, token, 0, new Rect(0, 0, realWidth, realHeight), new Rect(0, 0, width, height));
            } finally {
                closeTx.invoke(null);
            }
            surfaceControlDisplay = token;
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "SurfaceControl physical mirror unavailable: " + safeMessage(error));
            return false;
        }
    }

    private synchronized void releaseMirrorPipeline() {
        try {
            if (mirrorDisplay != null) {
                mirrorDisplay.setSurface(null);
                mirrorDisplay.release();
            }
        } catch (Throwable ignored) {}
        mirrorDisplay = null;

        if (surfaceControlDisplay != null) {
            try {
                Class<?> sc = Class.forName("android.view.SurfaceControl");
                sc.getMethod("destroyDisplay", IBinder.class).invoke(null, surfaceControlDisplay);
            } catch (Throwable ignored) {}
            surfaceControlDisplay = null;
        }

        try { if (h264Encoder != null) h264Encoder.close(); } catch (Throwable ignored) {}
        try { if (surfaceTee != null) surfaceTee.close(); } catch (Throwable ignored) {}
        try { frames.close(); } catch (Throwable ignored) {}
        try { if (frameThread != null) frameThread.quitSafely(); } catch (Throwable ignored) {}

        h264Encoder = null;
        encodedWidth = 0;
        encodedHeight = 0;
        surfaceTee = null;
        reader = null;
        frameThread = null;
        captureBackend = "none";
    }

    private void listenForFrames(ImageReader imageReader, FrameLeaseStore<CapturedFrame> store, HandlerThread thread) {
        imageReader.setOnImageAvailableListener(source -> {
            Image image = null;
            try {
                image = source.acquireLatestImage();
                if (image == null || !isCapturePermitted()) return;
                long atMs = System.currentTimeMillis();
                store.publish(new CapturedFrame(image, image.getWidth(), image.getHeight(), atMs));
                image = null;
                latestFrameAtMs = atMs;
                if (streamEnabled && active && listener != null) {
                    scheduleStreamPush();
                }
            } catch (Throwable ignored) {
            } finally {
                if (image != null) {
                    try { image.close(); } catch (Throwable ignored) {}
                }
            }
        }, new Handler(thread.getLooper()));
    }

    private void registerDisplayListener() {
        unregisterDisplayListener();
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) return;
        displayListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int displayId) {}
            @Override public void onDisplayRemoved(int displayId) {}
            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY || !active) return;
                handlePhysicalDisplayChanged();
            }
        };
        dm.registerDisplayListener(displayListener, new Handler(Looper.getMainLooper()));
    }

    private void unregisterDisplayListener() {
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null && displayListener != null) {
            try { dm.unregisterDisplayListener(displayListener); } catch (Throwable ignored) {}
        }
        displayListener = null;
    }

    private synchronized void handlePhysicalDisplayChanged() {
        if (!active) return;
        if (!isScreenInteractiveAndUnlocked()) {
            Listener l = listener;
            stop();
            if (l != null) l.onScreenLocked();
            return;
        }
        int[] dims = readPhysicalDisplayMetrics();
        if (dims[2] == width && dims[3] == height && dims[5] == rotation) return;
        boolean wasJpeg = streamEnabled;
        boolean wasH264 = h264StreamEnabled;
        if (openMirrorPipeline()) {
            setStreamConfig(wasJpeg, wasH264);
            Listener l = listener;
            if (l != null) l.onDisplayChanged(width, height, density, rotation);
        }
    }

    private int[] readPhysicalDisplayMetrics() {
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display def = dm.getDisplay(Display.DEFAULT_DISPLAY);
            DisplayMetrics m = new DisplayMetrics();
            def.getRealMetrics(m);
            int rw = Math.max(MIN_SIDE, m.widthPixels & ~1);
            int rh = Math.max(MIN_SIDE, m.heightPixels & ~1);
            int w = rw;
            int h = rh;
            int dpi = Math.max(120, Math.min(640, m.densityDpi));
            if ((long) w * h > MAX_PIXELS) {
                double scale = Math.sqrt(MAX_PIXELS / (double) ((long) w * h));
                w = Math.max(MIN_SIDE, ((int) (w * scale)) & ~1);
                h = Math.max(MIN_SIDE, ((int) (h * scale)) & ~1);
                dpi = Math.max(120, Math.min(640, (int) Math.round(dpi * scale)));
            }
            return new int[]{rw, rh, w, h, dpi, def.getRotation()};
        } catch (Throwable t) {
            return new int[]{1080, 2400, 1080, 2400, 420, Surface.ROTATION_0};
        }
    }

    // ---- Security & permission gates ----

    boolean isCapturePermitted() {
        return active && isScreenInteractiveAndUnlocked();
    }

    private boolean isScreenInteractiveAndUnlocked() {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return false;
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) return false;
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display def = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            return def == null || def.getState() == Display.STATE_ON;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Pure decision helper, unit-tested independently of Android services. */
    static String evaluateInputGate(
            boolean active,
            boolean allowControl,
            boolean paused,
            boolean screenUnlocked,
            long nowUptimeMs,
            long ownerTouchUntilUptimeMs,
            String topComponent
    ) {
        if (!active) return "assist_inactive";
        if (!screenUnlocked) return "screen_locked";
        if (!allowControl) return "view_only";
        if (paused) return "assist_paused";
        if (nowUptimeMs < ownerTouchUntilUptimeMs) return "owner_priority";
        if (isProtectedComponent(topComponent)) return "blocked_consent";
        return null;
    }

    static boolean isProtectedComponent(String component) {
        if (component == null || component.isEmpty()) return false;
        return component.startsWith(HOST_PACKAGE_PREFIX)
                || component.endsWith("/.AssistConsentActivity")
                || component.endsWith(".AssistConsentActivity");
    }

    static boolean isPointInExcludedBounds(int x, int y, int left, int top, int right, int bottom, int margin) {
        if (right <= left || bottom <= top) return false;
        return x >= left - margin && x <= right + margin && y >= top - margin && y <= bottom + margin;
    }

    private boolean checkInputAllowed() {
        String denial = evaluateInputGate(
                active, allowControl, paused, isScreenInteractiveAndUnlocked(),
                SystemClock.uptimeMillis(), ownerTouchUntilUptimeMs,
                DisplayContentInspector.defaultTopComponent()
        );
        if (denial != null) return fail(denial);
        return true;
    }

    private int toRealX(int x) {
        if (width <= 0 || realWidth <= 0 || width == realWidth) return x;
        return Math.max(0, Math.min(realWidth - 1, Math.round(x * (realWidth / (float) width))));
    }

    private int toRealY(int y) {
        if (height <= 0 || realHeight <= 0 || height == realHeight) return y;
        return Math.max(0, Math.min(realHeight - 1, Math.round(y * (realHeight / (float) height))));
    }

    private boolean hitsExcludedOverlay(int x, int y) {
        return isPointInExcludedBounds(toRealX(x), toRealY(y),
                excludeLeft, excludeTop, excludeRight, excludeBottom, OVERLAY_MARGIN_PX);
    }

    // ---- Physical display input injection ----

    boolean tap(int x, int y) {
        if (!checkInputAllowed()) return false;
        if (hitsExcludedOverlay(x, y)) return fail("blocked_overlay");
        int rx = toRealX(x), ry = toRealY(y);
        synchronized (inputLock) {
            try {
                resetStuckPointerLocked();
                long downTime = SystemClock.uptimeMillis();
                MotionEvent down = obtainTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, rx, ry, 0.72f);
                MotionEvent up = obtainTouchEvent(downTime, downTime + 45L, MotionEvent.ACTION_UP, rx, ry, 0f);
                try {
                    injectPhysical(down, INJECT_WAIT);
                    SystemClock.sleep(45L);
                    injectPhysical(up, INJECT_WAIT);
                } finally {
                    down.recycle();
                    up.recycle();
                }
                return true;
            } catch (Throwable t) {
                return fail(safeMessage(t));
            }
        }
    }

    boolean touch(int action, int actionIndex, int[] ids, int[] xs, int[] ys, long clientDownMs, long clientEventMs) {
        if (!checkInputAllowed()) {
            synchronized (inputLock) { resetStuckPointerLocked(); }
            return false;
        }
        int n = ids.length;
        int[] rxs = new int[n], rys = new int[n];
        for (int i = 0; i < n; i++) {
            if (hitsExcludedOverlay(xs[i], ys[i])) {
                synchronized (inputLock) { resetStuckPointerLocked(); }
                return fail("blocked_overlay");
            }
            rxs[i] = toRealX(xs[i]);
            rys[i] = toRealY(ys[i]);
        }
        synchronized (inputLock) {
            try {
                long now = SystemClock.uptimeMillis();
                int masked = action & MotionEvent.ACTION_MASK;
                if (masked == MotionEvent.ACTION_DOWN) {
                    activeTouchDownUptimeMs = now;
                    touchClockOffsetMs = now - clientDownMs;
                    lastTouchEventUptimeMs = now;
                    pointerDown = true;
                } else if (activeTouchDownUptimeMs == 0L) {
                    activeTouchDownUptimeMs = now;
                    touchClockOffsetMs = now - clientDownMs;
                    lastTouchEventUptimeMs = now;
                }
                long eventTime = Math.max(lastTouchEventUptimeMs, Math.min(now + 20L, clientEventMs + touchClockOffsetMs));
                if (eventTime < activeTouchDownUptimeMs) eventTime = activeTouchDownUptimeMs;
                lastTouchEventUptimeMs = eventTime;

                MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[n];
                MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[n];
                float pressure = (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) ? 0f : 0.72f;
                for (int i = 0; i < n; i++) {
                    props[i] = new MotionEvent.PointerProperties();
                    props[i].id = ids[i];
                    props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                    coords[i] = new MotionEvent.PointerCoords();
                    coords[i].x = rxs[i];
                    coords[i].y = rys[i];
                    coords[i].pressure = pressure;
                    coords[i].size = 0.05f;
                }
                int packedAction = (masked == MotionEvent.ACTION_POINTER_DOWN || masked == MotionEvent.ACTION_POINTER_UP)
                        ? masked | (actionIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        : masked;
                MotionEvent event = MotionEvent.obtain(
                        activeTouchDownUptimeMs, eventTime, packedAction, n, props, coords,
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                try {
                    boolean sync = masked != MotionEvent.ACTION_MOVE;
                    boolean ok = injectPhysical(event, sync ? INJECT_WAIT : INJECT_ASYNC);
                    lastPointerX = rxs[0];
                    lastPointerY = rys[0];
                    if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                        pointerDown = false;
                        activeTouchDownUptimeMs = 0L;
                    }
                    return ok || fail("touch injection refused");
                } finally {
                    event.recycle();
                }
            } catch (Throwable t) {
                pointerDown = false;
                activeTouchDownUptimeMs = 0L;
                return fail(safeMessage(t));
            }
        }
    }

    boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        if (!checkInputAllowed()) return false;
        if (hitsExcludedOverlay(x1, y1) || hitsExcludedOverlay(x2, y2)) return fail("blocked_overlay");
        int rx1 = toRealX(x1), ry1 = toRealY(y1), rx2 = toRealX(x2), ry2 = toRealY(y2);
        int dur = Math.max(80, Math.min(durationMs, 3000));
        synchronized (inputLock) {
            try {
                resetStuckPointerLocked();
                long downTime = SystemClock.uptimeMillis();
                int steps = Math.max(4, Math.min(18, dur / 30));
                MotionEvent down = obtainTouchEvent(downTime, downTime, MotionEvent.ACTION_DOWN, rx1, ry1, 0.65f);
                try { injectPhysical(down, INJECT_WAIT); } finally { down.recycle(); }
                for (int i = 1; i < steps; i++) {
                    if (!checkInputAllowed()) {
                        resetStuckPointerLocked();
                        return false;
                    }
                    float t = (float) i / steps;
                    int x = Math.round(rx1 + (rx2 - rx1) * t);
                    int y = Math.round(ry1 + (ry2 - ry1) * t);
                    if (isPointInExcludedBounds(x, y, excludeLeft, excludeTop, excludeRight, excludeBottom, OVERLAY_MARGIN_PX)) {
                        MotionEvent cancel = obtainTouchEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x, y, 0f);
                        try { injectPhysical(cancel, INJECT_WAIT); } finally { cancel.recycle(); }
                        return fail("blocked_overlay");
                    }
                    long eventTime = downTime + Math.round(dur * t);
                    long rem = eventTime - SystemClock.uptimeMillis();
                    if (rem > 0) SystemClock.sleep(rem);
                    MotionEvent move = obtainTouchEvent(downTime, Math.max(eventTime, SystemClock.uptimeMillis()),
                            MotionEvent.ACTION_MOVE, x, y, 0.65f);
                    try { injectPhysical(move, INJECT_ASYNC); } finally { move.recycle(); }
                }
                long upTime = downTime + dur;
                long rem = upTime - SystemClock.uptimeMillis();
                if (rem > 0) SystemClock.sleep(rem);
                MotionEvent up = obtainTouchEvent(downTime, Math.max(upTime, SystemClock.uptimeMillis()),
                        MotionEvent.ACTION_UP, rx2, ry2, 0f);
                try { injectPhysical(up, INJECT_WAIT); } finally { up.recycle(); }
                return true;
            } catch (Throwable t) {
                pointerDown = false;
                return fail(safeMessage(t));
            }
        }
    }

    boolean scroll(int x, int y, float dx, float dy) {
        if (!checkInputAllowed()) return false;
        if (hitsExcludedOverlay(x, y)) return fail("blocked_overlay");
        int rx = toRealX(x), ry = toRealY(y);
        synchronized (inputLock) {
            long now = SystemClock.uptimeMillis();
            MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
            props.id = 0;
            props.toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.x = rx;
            coords.y = ry;
            coords.setAxisValue(MotionEvent.AXIS_HSCROLL, dx);
            coords.setAxisValue(MotionEvent.AXIS_VSCROLL, dy);
            MotionEvent event = MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_SCROLL, 1,
                    new MotionEvent.PointerProperties[]{props},
                    new MotionEvent.PointerCoords[]{coords},
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            try {
                return injectPhysical(event, INJECT_ASYNC) || fail("scroll injection refused");
            } catch (Throwable t) {
                return fail(safeMessage(t));
            } finally {
                event.recycle();
            }
        }
    }

    boolean key(int keycode) {
        if (!checkInputAllowed()) return false;
        try {
            long downTime = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keycode, 0);
            KeyEvent up = new KeyEvent(downTime, downTime + 28L, KeyEvent.ACTION_UP, keycode, 0);
            down.setSource(InputDevice.SOURCE_KEYBOARD);
            up.setSource(InputDevice.SOURCE_KEYBOARD);
            injectPhysical(down, INJECT_WAIT);
            SystemClock.sleep(28L);
            injectPhysical(up, INJECT_WAIT);
            return true;
        } catch (Throwable t) {
            return fail(safeMessage(t));
        }
    }

    boolean keyEvent(int keycode, boolean down, int meta, int repeat) {
        if (!checkInputAllowed()) return false;
        try {
            long now = SystemClock.uptimeMillis();
            KeyEvent event = new KeyEvent(now, now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
                    keycode, Math.max(0, repeat), meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            return injectPhysical(event, INJECT_ASYNC) || fail("key injection refused");
        } catch (Throwable t) {
            return fail(safeMessage(t));
        }
    }

    boolean text(String text) {
        if (!checkInputAllowed()) return false;
        if (text == null || text.isEmpty()) return true;
        try {
            KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
            KeyEvent[] events = kcm.getEvents(text.toCharArray());
            if (events == null || events.length == 0) return fail("text_commit_failed");
            long downTime = SystemClock.uptimeMillis();
            for (KeyEvent event : events) {
                long now = SystemClock.uptimeMillis();
                if (event.getAction() == KeyEvent.ACTION_DOWN) downTime = now;
                KeyEvent dated = new KeyEvent(downTime, Math.max(now, downTime), event.getAction(),
                        event.getKeyCode(), 0, event.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD,
                        event.getScanCode(), event.getFlags(), InputDevice.SOURCE_KEYBOARD);
                injectPhysical(dated, INJECT_WAIT);
            }
            return true;
        } catch (Throwable t) {
            return fail(safeMessage(t));
        }
    }

    private void resetStuckPointerLocked() {
        if (!pointerDown) return;
        pointerDown = false;
        long down = activeTouchDownUptimeMs > 0L ? activeTouchDownUptimeMs : SystemClock.uptimeMillis();
        activeTouchDownUptimeMs = 0L;
        MotionEvent cancel = obtainTouchEvent(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL,
                lastPointerX, lastPointerY, 0f);
        try {
            injectPhysical(cancel, INJECT_WAIT);
        } catch (Throwable ignored) {
        } finally {
            cancel.recycle();
        }
    }

    private static MotionEvent obtainTouchEvent(long downTime, long eventTime, int action, int x, int y, float pressure) {
        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = 0;
        props.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = pressure;
        coords.size = 0.05f;
        return MotionEvent.obtain(
                downTime, eventTime, action, 1,
                new MotionEvent.PointerProperties[]{props},
                new MotionEvent.PointerCoords[]{coords},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    private static void resolveInputInjector() throws Exception {
        if (cachedInputManager != null && cachedInjectTwoArg != null) return;
        Class<?> inputManagerClass = Class.forName(Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ? "android.hardware.input.InputManagerGlobal" : "android.hardware.input.InputManager");
        Object manager = inputManagerClass.getDeclaredMethod("getInstance").invoke(null);
        Method inject = inputManagerClass.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
        inject.setAccessible(true);
        try {
            Method setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
            setDisplay.setAccessible(true);
            cachedSetDisplayId = setDisplay;
        } catch (Throwable ignored) {
        }
        cachedInputManager = manager;
        cachedInjectTwoArg = inject;
    }

    private boolean injectPhysical(InputEvent event, int mode) throws Exception {
        resolveInputInjector();
        Method setDisplay = cachedSetDisplayId;
        if (setDisplay != null) {
            try { setDisplay.invoke(event, Display.DEFAULT_DISPLAY); } catch (Throwable ignored) {}
        }
        injectingRemote = true;
        lastRemoteInjectUptimeMs = SystemClock.uptimeMillis();
        try {
            Object result = cachedInjectTwoArg.invoke(cachedInputManager, event, mode);
            lastRemoteInjectUptimeMs = SystemClock.uptimeMillis();
            return !(result instanceof Boolean) || ((Boolean) result);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof SecurityException) {
                throw new SecurityException(PlatformCompat.INPUT_INJECTION_DENIED, failure.getCause());
            }
            throw failure;
        } finally {
            injectingRemote = false;
        }
    }

    private static int bitRateFor(int w, int h) {
        long pixels = (long) w * h;
        if (pixels >= 1_500_000L) return 6_000_000;
        if (pixels >= 900_000L) return 3_500_000;
        return 2_000_000;
    }

    private boolean fail(String detail) {
        lastError = detail == null ? "operation failed" : detail;
        return false;
    }

    private static String safeMessage(Throwable t) {
        String msg = t.getMessage();
        return msg == null || msg.isEmpty() ? t.getClass().getSimpleName() : msg;
    }

    private static final class CapturedFrame implements AutoCloseable {
        final Image image;
        final int width;
        final int height;
        final long atMs;
        private byte[] cachedJpeg;

        CapturedFrame(Image image, int width, int height, long atMs) {
            this.image = image;
            this.width = width;
            this.height = height;
            this.atMs = atMs;
        }

        synchronized byte[] jpeg(int maxWidth, int quality) {
            if (cachedJpeg != null) return cachedJpeg;
            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) return null;
            ByteBuffer buffer = planes[0].getBuffer().duplicate();
            buffer.rewind();
            int pixelStride = Math.max(planes[0].getPixelStride(), 1);
            int rowStride = planes[0].getRowStride();
            int rowBytes = width * pixelStride;
            int rowPadding = Math.max(0, rowStride - rowBytes);
            int bitmapWidth = width + rowPadding / pixelStride;
            Bitmap source;
            long fullPaddedBytes = (long) bitmapWidth * height * pixelStride;
            if (rowPadding == 0 || (rowPadding % pixelStride == 0 && buffer.remaining() >= fullPaddedBytes)) {
                source = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888);
                source.copyPixelsFromBuffer(buffer);
                if (bitmapWidth != width) {
                    Bitmap cropped = Bitmap.createBitmap(source, 0, 0, width, height);
                    source.recycle();
                    source = cropped;
                }
            } else {
                byte[] packed = new byte[rowBytes * height];
                int limit = buffer.limit();
                for (int row = 0; row < height; row++) {
                    int srcOffset = row * rowStride;
                    if (srcOffset + rowBytes > limit) break;
                    buffer.position(srcOffset);
                    buffer.get(packed, row * rowBytes, rowBytes);
                }
                source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                source.copyPixelsFromBuffer(ByteBuffer.wrap(packed));
            }
            int targetWidth = Math.min(width, Math.max(maxWidth, 1));
            int targetHeight = Math.max(1, Math.round(height * (targetWidth / (float) width)));
            Bitmap scaled = targetWidth == width ? source : Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out);
                cachedJpeg = out.toByteArray();
                return cachedJpeg;
            } finally {
                if (scaled != source) scaled.recycle();
                source.recycle();
            }
        }

        @Override
        public void close() {
            image.close();
        }
    }
}
