package com.frostwork.bgenhance.hooks.athena;

import static org.junit.Assert.*;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.junit.Test;

public class Pjz110AthenaTest {
    @Test public void mapsWithoutChangingTerminalArgumentOrder() {
        assertEquals(Pjz110Athena.CLEAR + "m", Pjz110Athena.type("b4.e1"));
        assertEquals(Pjz110Athena.CLEAR + "e", Pjz110Athena.type("b4.x"));
        assertEquals("I0", Pjz110Athena.method("b4.x", "C0"));
        assertEquals("E0", Pjz110Athena.method("b4.x", "z0"));
        String[] params = {"e4.z", "e4.y", "d3.a"};
        Pjz110Athena.mapParameters("e4.t", "S0", params);
        assertEquals("R0", Pjz110Athena.method("e4.t", "S0"));
        assertArrayEquals(new String[]{Pjz110Athena.CLEAR + "releasememory.c", "s1.y", "r0.a"}, params);
        assertEquals("Z0", Pjz110Athena.method("b4.x", "S0"));
    }

    @Test public void onlyThreeCallersUseBundle() {
        String record = "com.oplus.app.athena.ClearRecord";
        for (String name : new String[]{"D0", "E0", "F0", "R0", "S0", "z0"}) {
            String[] args = {record, "int"};
            Pjz110Athena.mapParameters("b4.x", name, args);
            assertEquals("D0 E0 F0".contains(name) ? "android.os.Bundle" : record, args[0]);
            assertEquals("int", args[1]);
        }
    }

    @Test public void resolvesOnlyExactSharedMemoryExecutor() {
        Method method = Pjz110Athena.memoryGuardSharedMethod(
                getClass().getClassLoader());
        assertNotNull(method);
        assertEquals(Pjz110Athena.MEMORY_SHARED, method.getDeclaringClass().getName());
        assertEquals(Pjz110Athena.MEMORY_SHARED_METHOD, method.getName());
        assertEquals(Modifier.PUBLIC, method.getModifiers());
        assertEquals(void.class, method.getReturnType());
        assertArrayEquals(
                new Class<?>[]{
                    int.class,
                    int.class,
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    int.class,
                    String.class,
                    String.class,
                    String.class
                },
                method.getParameterTypes());
    }
}
