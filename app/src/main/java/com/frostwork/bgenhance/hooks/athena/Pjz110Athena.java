package com.frostwork.bgenhance.hooks.athena;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** PJZ110 F.07 Athena cabbb905. Still require every exact signature and accessor. */
final class Pjz110Athena {
    private Pjz110Athena() {}

    static final String CLEAR = "com.oplus.athena.systemservice.action.prockill.clear.";
    static final String MEMORY = CLEAR + "releasememory.MemoryReleaser";
    static final String MEMORY_SHARED = CLEAR + "c";
    static final String MEMORY_SHARED_METHOD = "h";
    static final String MEMORY_ENTRY_METHOD = "i";

    static boolean enabled() {
        return "PJZ110".equals(android.os.Build.MODEL) && android.os.Build.VERSION.SDK_INT == 37;
    }

    static String type(String name) {
        return switch (name) {
            case "b4.e1" -> CLEAR + "m";
            case "b4.x" -> CLEAR + "e";
            case "e4.t" -> MEMORY;
            case "e4.a0" -> "s1.z";
            case "e4.y" -> "s1.y";
            case "e4.z" -> CLEAR + "releasememory.c";
            case "d3.a" -> "r0.a";
            default -> name;
        };
    }

    static String method(String owner, String name) {
        return switch (owner + "." + name) {
            case "b4.x.C0" -> "I0";
            case "b4.x.D0" -> "J0";
            case "b4.x.E0" -> "K0";
            case "b4.x.F0" -> "M0";
            case "b4.x.P0" -> "W0";
            case "b4.x.R0" -> "Y0";
            case "b4.x.S0" -> "Z0";
            case "b4.x.z0" -> "E0";
            case "e4.t.T0" -> "S0";
            case "e4.t.S0" -> "R0";
            case "e4.t.m1" -> "h1";
            case "e4.t.I" -> "J";
            case "e4.t.U0" -> "T0";
            default -> name;
        };
    }

    static void mapParameters(String owner, String name, String[] types) {
        for (int i = 0; i < types.length; i++) types[i] = type(types[i]);
        // The three callers now take a Bundle. Their hooked callee still takes ClearRecord.
        if ("b4.x".equals(owner) && ("D0".equals(name) || "E0".equals(name) || "F0".equals(name))) {
            types[0] = "android.os.Bundle";
        }
    }

    /**
     * F.07 added a shared process executor below MemoryReleaser. It receives
     * the effective action code as argument 6 and is the last Athena-owned
     * point before utils.p.e records and performs the kill.
     */
    static Method memoryGuardSharedMethod(ClassLoader loader) {
        try {
            Class<?> owner = Class.forName(MEMORY_SHARED, false, loader);
            Method method = owner.getDeclaredMethod(
                    MEMORY_SHARED_METHOD,
                    int.class,
                    int.class,
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    int.class,
                    String.class,
                    String.class,
                    String.class);
            if (method.getDeclaringClass() != owner
                    || method.getModifiers() != Modifier.PUBLIC
                    || method.getReturnType() != void.class) {
                return null;
            }
            method.setAccessible(true);
            return method;
        } catch (ClassNotFoundException
                | NoSuchMethodException
                | LinkageError
                | RuntimeException error) {
            return null;
        }
    }

    static Method memoryGuardEntryMethod(ClassLoader loader) {
        try {
            Class<?> owner = Class.forName(MEMORY_SHARED, false, loader);
            Method method = owner.getDeclaredMethod(
                    MEMORY_ENTRY_METHOD,
                    int.class,
                    int.class,
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    String.class,
                    String.class,
                    String.class);
            if (method.getDeclaringClass() != owner
                    || method.getModifiers() != Modifier.PUBLIC
                    || method.getReturnType() != void.class) {
                return null;
            }
            method.setAccessible(true);
            return method;
        } catch (ClassNotFoundException
                | NoSuchMethodException
                | LinkageError
                | RuntimeException error) {
            return null;
        }
    }
}
