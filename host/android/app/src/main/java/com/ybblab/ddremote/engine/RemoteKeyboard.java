// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.content.ComponentName;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/**
 * Makes the DD-Remote keyboard the phone's input method while a controller is connected, and gives the owner's own
 * keyboard back afterwards. Android binds one input method at a time; with the DD-Remote keyboard bound, an editor on
 * the virtual display receives the controller's text exactly as a keyboard would type it, and no other keyboard
 * appears in the picture. The keyboard itself also hands the phone back as soon as the owner types on it.
 */
final class RemoteKeyboard {
    private static final String TAG = "RemoteKeyboard";
    private static final String DEFAULT_DEVICE_INPUT_METHOD = "default_device_input_method";

    private final String id;
    private final File saved;
    private final Methods methods;

    RemoteKeyboard(String packageName, File saved) {
        this(new ComponentName(packageName, "com.ybblab.ddremote.RemoteInputMethod").flattenToShortString(),
                saved, new Methods());
    }

    RemoteKeyboard(String id, File saved, Methods methods) {
        this.id = id;
        this.saved = saved;
        this.methods = methods;
    }

    /** Never take over the keyboard without a durable way back, including after an engine crash. */
    synchronized boolean select() {
        String current = methods.current();
        if (current == null) return false;
        if (id.equals(current)) return true;
        String owner = methods.phone(current);
        if (owner == null || id.equals(owner) || !save(owner)) return false;
        if (!methods.ime("enable", id)) return false;
        // The owner may have picked another keyboard while the commands were in flight.
        if (!current.equals(methods.current())) return false;
        methods.ime("set", id);
        return selected();
    }

    boolean selected() {
        return id.equals(methods.current());
    }

    /** Called on disconnect and also on engine startup, before accepting a new session. */
    synchronized void restore() {
        if (!saved.isFile()) return;
        long started = System.nanoTime();
        for (int attempt = 0; attempt < 3; attempt++) {
            if (restoreOnce()) return;
            // Do not multiply a shell command timeout on the synchronous shutdown path.
            if (attempt == 2 || System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(1)) break;
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean restoreOnce() {
        String owner = load();
        if (owner == null) return false;
        String current = methods.current();
        if (current == null) return false;
        String phone = methods.phone(current);
        if (phone == null) return false;
        if (id.equals(phone) || id.equals(current)) {
            // A virtual device can still have our IME selected after the owner
            // chose a different keyboard on the phone. Prefer that live choice.
            String target = id.equals(phone) ? owner : phone;
            methods.ime("set", target);
            // A successful shell exit alone does not mean Android changed the selected IME.
            current = methods.current();
            if (current == null || id.equals(current) || !target.equals(methods.phone(current))) return false;
        }
        // Another keyboard may have been picked manually. Never replace that choice.
        // Disabling a still-selected IME would let Android choose an arbitrary fallback.
        if (!methods.ime("disable", id)) return false;
        return saved.delete() || !saved.exists();
    }

    private boolean save(String owner) {
        byte[] data = owner.getBytes(StandardCharsets.UTF_8);
        if (data.length > 512) return false;
        File pending = new File(saved.getParentFile(), saved.getName() + ".tmp");
        try {
            Files.write(pending.toPath(), data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            Files.move(pending.toPath(), saved.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException error) {
            methods.warn("Could not remember the owner's keyboard", error);
            return false;
        }
    }

    private String load() {
        try {
            if (!saved.isFile() || saved.length() > 512) return null;
            String owner = methods.component(new String(Files.readAllBytes(saved.toPath()), StandardCharsets.UTF_8).trim());
            return id.equals(owner) ? null : owner;
        } catch (IOException error) {
            methods.warn("Could not read the owner's keyboard", error);
            return null;
        }
    }

    /** Read through the shell because the engine's context does not belong to the shell package. */
    static class Methods {
        String component(String value) {
            ComponentName name = value == null ? null : ComponentName.unflattenFromString(value);
            return name == null ? null : name.flattenToShortString();
        }

        String current() {
            return component(command("settings", "get", "secure", Settings.Secure.DEFAULT_INPUT_METHOD));
        }

        String phone(String current) {
            // Android 15+ can keep the phone keyboard separate while a virtual device has focus.
            // A missing setting is normal. A failed read must not be mistaken for one.
            String value = command("settings", "get", "secure", DEFAULT_DEVICE_INPUT_METHOD);
            return "null".equals(value) || "".equals(value) ? current : component(value);
        }

        boolean ime(String action, String method) {
            return command("input_method", "ime", action, method) != null;
        }

        void warn(String message, Exception error) {
            Log.w(TAG, message, error);
        }
    }

    private static String command(String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "/system/bin/cmd";
        System.arraycopy(args, 0, command, 1, args.length);
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                Log.w(TAG, String.join(" ", args) + " timed out");
                return null;
            }
            try (InputStream output = process.getInputStream()) {
                String text = new String(output.readNBytes(4096), StandardCharsets.UTF_8).trim();
                if (process.exitValue() == 0) return text;
                Log.w(TAG, String.join(" ", args) + ": " + text);
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not run " + args[0], error);
        }
        return null;
    }
}
