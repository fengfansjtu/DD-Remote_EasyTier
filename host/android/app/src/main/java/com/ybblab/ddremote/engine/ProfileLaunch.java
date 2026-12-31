// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.engine;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Discovers active secondary profiles (such as app clones, work profiles, or private spaces),
 * enumerates their launcher activities, and resolves per-profile package UIDs from the shell engine.
 */
final class ProfileLaunch {
    static final int PER_USER_RANGE = 100_000;

    // Standard Android UserInfo flags (mirrors android.content.pm.UserInfo constants).
    static final int FLAG_GUEST = 0x00000004;
    static final int FLAG_RESTRICTED = 0x00000008;
    static final int FLAG_MANAGED_PROFILE = 0x00000020;
    static final int FLAG_DISABLED = 0x00000040;
    static final int FLAG_EPHEMERAL = 0x00000100;
    static final int FLAG_DEMO = 0x00000200;
    static final int FLAG_FULL = 0x00000400;
    static final int FLAG_PROFILE = 0x00001000;

    enum Kind {
        MAIN("main"),
        CLONE("clone"),
        WORK("work"),
        PRIVATE("private"),
        OTHER("other");

        final String wire;

        Kind(String wire) {
            this.wire = wire;
        }
    }

    static final class Target {
        final ComponentName component;
        final int user;

        Target(ComponentName component, int user) {
            this.component = component;
            this.user = user;
        }
    }

    static final class Profile {
        final int id;
        final String name;
        final Kind kind;
        final boolean running;

        Profile(int id, String name, Kind kind, boolean running) {
            this.id = id;
            this.name = name;
            this.kind = kind;
            this.running = running;
        }
    }

    private ProfileLaunch() {}

    static String policyKey(String packageName, int user, int engineUser) {
        return user == engineUser ? packageName : packageName + "@u" + user;
    }

    static String policyPackage(String key) {
        if (key == null) return "";
        int marker = key.lastIndexOf("@u");
        return marker > 0 ? key.substring(0, marker) : key;
    }

    static int policyUser(String key, int engineUser) {
        if (key == null || key.isEmpty()) return -1;
        int marker = key.lastIndexOf("@u");
        if (marker < 0) return engineUser;
        if (marker == 0 || marker + 2 >= key.length()) return -1;
        try {
            int user = Integer.parseInt(key.substring(marker + 2));
            return user >= 0 && user != engineUser ? user : -1;
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    /**
     * Classifies a system user into an allowed owner-scoped profile kind, or returns null when the
     * user should be excluded (stopped users, guests, demos, disabled users, or independent full users).
     */
    static Kind classifyProfile(
            int id,
            int engineUser,
            String name,
            String userType,
            int flags,
            int profileGroupId,
            boolean running
    ) {
        if (id < 0) return null;
        if (id == engineUser) return Kind.MAIN;
        if (!running) return null;
        int excludedFlags = FLAG_GUEST | FLAG_RESTRICTED | FLAG_DISABLED | FLAG_EPHEMERAL | FLAG_DEMO;
        if ((flags & excludedFlags) != 0) return null;
        if (profileGroupId >= 0 && profileGroupId != engineUser) return null;

        if (userType != null && !userType.isEmpty()) {
            String upper = userType.toUpperCase(Locale.ROOT);
            if (upper.contains("FULL") && !upper.contains("PROFILE")) return null;
            if (upper.contains("GUEST") || upper.contains("DEMO") || upper.contains("RESTRICTED")) return null;
            if (upper.contains("CLONE")) return Kind.CLONE;
            if (upper.contains("MANAGED")) return Kind.WORK;
            if (upper.contains("PRIVATE")) return Kind.PRIVATE;
            if (upper.contains("PROFILE")) {
                return Kind.OTHER;
            }
        }

        if ((flags & FLAG_MANAGED_PROFILE) != 0) {
            return Kind.WORK;
        }
        // Independent full secondary OS users belong to another person and must stay isolated.
        if ((flags & FLAG_FULL) != 0) return null;
        if ((flags & FLAG_PROFILE) != 0) {
            return looksLikeCloneName(name) ? Kind.CLONE : Kind.OTHER;
        }
        // Non-full running companion users (such as app-clone users on devices without standard profile flags).
        return Kind.CLONE;
    }

    private static boolean looksLikeCloneName(String name) {
        if (name == null || name.trim().isEmpty()) return true;
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return lower.contains("clone") || lower.contains("multi") || lower.contains("dual")
                || lower.contains("twin") || lower.contains("parallel") || lower.contains("xspace")
                || lower.contains("分身") || lower.contains("双开");
    }

    /** Active profiles belonging to the host user: always includes the host user first. */
    static List<Profile> profiles(Context context, int engineUser) {
        Map<Integer, Profile> byId = new LinkedHashMap<>();
        List<Profile> reflected = profilesFromUserManager(context, engineUser);
        if (!reflected.isEmpty()) {
            for (Profile p : reflected) byId.put(p.id, p);
        } else {
            for (Profile p : parseUserList(run("/system/bin/cmd", "user", "list"), engineUser)) {
                byId.put(p.id, p);
            }
        }
        if (!byId.containsKey(engineUser)) {
            byId.put(engineUser, new Profile(engineUser, "User " + engineUser, Kind.MAIN, true));
        }
        List<Profile> list = new ArrayList<>(byId.values());
        list.sort((a, b) -> {
            if (a.id == engineUser) return -1;
            if (b.id == engineUser) return 1;
            return Integer.compare(a.id, b.id);
        });
        return list;
    }

    private static List<Profile> profilesFromUserManager(Context context, int engineUser) {
        List<Profile> result = new ArrayList<>();
        if (context == null) return result;
        try {
            UserManager um = context.getSystemService(UserManager.class);
            if (um == null) return result;
            List<?> users = invokeGetUsers(um);
            if (users == null || users.isEmpty()) return result;
            Method isRunning = null;
            try {
                isRunning = UserManager.class.getMethod("isUserRunning", int.class);
            } catch (NoSuchMethodException ignored) {
            }
            for (Object info : users) {
                if (info == null) continue;
                Class<?> cls = info.getClass();
                int id = cls.getField("id").getInt(info);
                String name = stringField(cls, info, "name");
                String userType = stringField(cls, info, "userType");
                int flags = intField(cls, info, "flags", 0);
                int profileGroupId = intField(cls, info, "profileGroupId", -10000);
                if (profileGroupId < 0) profileGroupId = -1;
                boolean running = id == engineUser;
                if (!running && isRunning != null) {
                    try {
                        running = Boolean.TRUE.equals(isRunning.invoke(um, id));
                    } catch (Throwable ignored) {
                    }
                }
                Kind kind = classifyProfile(id, engineUser, name, userType, flags, profileGroupId, running);
                if (kind == null) continue;
                String cleanName = (name == null || name.trim().isEmpty()) ? "User " + id : name.trim();
                result.add(new Profile(id, cleanName, kind, running));
            }
        } catch (Throwable ignored) {
            return List.of();
        }
        return result;
    }

    private static List<?> invokeGetUsers(UserManager um) throws ReflectiveOperationException {
        try {
            return (List<?>) UserManager.class.getMethod("getUsers").invoke(um);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            return (List<?>) UserManager.class.getMethod("getAliveUsers").invoke(um);
        } catch (NoSuchMethodException ignored) {
        }
        return (List<?>) UserManager.class.getMethod("getUsers", boolean.class).invoke(um, true);
    }

    private static String stringField(Class<?> cls, Object target, String name) {
        try {
            Field f = cls.getField(name);
            Object v = f.get(target);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int intField(Class<?> cls, Object target, String name, int fallback) {
        try {
            return cls.getField(name).getInt(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** Parses `cmd user list` lines such as `UserInfo{999:MultiApp:40001010} running`. */
    static List<Profile> parseUserList(String output, int engineUser) {
        List<Profile> list = new ArrayList<>();
        if (output == null || output.isEmpty()) return list;
        for (String rawLine : output.split("\n")) {
            String line = rawLine.trim();
            int open = line.indexOf("UserInfo{");
            int close = open >= 0 ? line.indexOf('}', open + 9) : -1;
            if (open < 0 || close < 0) continue;
            String inside = line.substring(open + 9, close);
            int firstColon = inside.indexOf(':');
            int lastColon = inside.lastIndexOf(':');
            if (firstColon <= 0 || lastColon <= firstColon) continue;
            try {
                int id = Integer.parseInt(inside.substring(0, firstColon));
                String name = inside.substring(firstColon + 1, lastColon).trim();
                int flags = (int) Long.parseLong(inside.substring(lastColon + 1).trim(), 16);
                boolean running = line.contains("running");
                Kind kind = classifyProfile(id, engineUser, name, null, flags, -1, running);
                if (kind == null) continue;
                list.add(new Profile(id, name.isEmpty() ? "User " + id : name, kind, running));
            } catch (NumberFormatException ignored) {
            }
        }
        return list;
    }

    /** Launcher activities from every running secondary profile in [profiles]. */
    static List<Target> secondaryLauncherApps(List<Profile> profiles, int engineUser) {
        List<Target> apps = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Profile profile : profiles) {
            if (!profile.running || profile.id == engineUser) continue;
            String output = run("/system/bin/cmd", "package", "query-activities",
                    "--user", String.valueOf(profile.id), "--brief",
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER");
            for (String rawLine : output.split("\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("priority=") || line.startsWith("Activity")) continue;
                ComponentName component = ComponentName.unflattenFromString(line);
                if (component == null) continue;
                String dedupe = component.flattenToString() + "@u" + profile.id;
                if (seen.add(dedupe)) apps.add(new Target(component, profile.id));
            }
        }
        return apps;
    }

    /**
     * Resolves the exact Linux UID of [packageName] in [userId] so input method bindings and
     * per-UID audio mixes bind to the clone/profile instance rather than user 0.
     */
    static int resolvePackageUid(Context context, String packageName, int userId, int engineUser) {
        if (context == null || packageName == null || packageName.isEmpty() || userId < 0) return -1;
        PackageManager pm = context.getPackageManager();
        if (userId == engineUser) {
            try {
                return pm.getPackageUid(packageName, 0);
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
                return -1;
            }
        }
        try {
            Method asUser = PackageManager.class.getMethod("getPackageUidAsUser", String.class, int.class);
            int uid = (int) asUser.invoke(pm, packageName, userId);
            if (uid >= Process.FIRST_APPLICATION_UID) return uid;
        } catch (Throwable ignored) {
        }
        try {
            Method asUserFlags = PackageManager.class.getMethod("getPackageUidAsUser", String.class, int.class, int.class);
            int uid = (int) asUserFlags.invoke(pm, packageName, 0, userId);
            if (uid >= Process.FIRST_APPLICATION_UID) return uid;
        } catch (Throwable ignored) {
        }
        // Fallback when the app is also installed in the host profile: appId is shared across profiles.
        try {
            int hostUid = pm.getPackageUid(packageName, 0);
            if (hostUid >= Process.FIRST_APPLICATION_UID) {
                int appId = hostUid % PER_USER_RANGE;
                return userId * PER_USER_RANGE + appId;
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
        }
        return -1;
    }

    private static String run(String... command) {
        try {
            java.lang.Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(6, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            try (InputStream input = process.getInputStream()) {
                return new String(input.readNBytes(262144), StandardCharsets.UTF_8);
            }
        } catch (Exception error) {
            return "";
        }
    }
}
