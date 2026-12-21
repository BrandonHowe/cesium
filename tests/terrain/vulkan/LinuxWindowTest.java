package terrain.vulkan;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/** Unit tests for LinuxWindow X11 geometry cache and LWJGL/Vulkan bridge contracts. */
public final class LinuxWindowTest {
    private static void testWindowGeometryCache() throws Throwable {
        final int[] winW = {1920};
        final int[] winH = {1080};
        final int[] rootW = {2560};
        final int[] rootH = {1440};
        final int[] queries = {0};

        LinuxWindow.WindowGeometryCache cache = new LinuxWindow.WindowGeometryCache(
                new LinuxWindow.WindowGeometryCache.Queries() {
                    @Override
                    public int windowWidth(long dpy, long win) {
                        ++queries[0];
                        return win == 100L ? rootW[0] : winW[0];
                    }

                    @Override
                    public int windowHeight(long dpy, long win) {
                        ++queries[0];
                        return win == 100L ? rootH[0] : winH[0];
                    }
                });

        // 1. Steady-state pointer motion: 100 events should query window & root only ONCE (4 calls total, not 500).
        for (int i = 0; i < 100; ++i) {
            cache.ensureWindow(1L, 42L, false);
            cache.ensureRoot(1L, 100L);
        }
        if (cache.windowQueries != 1 || cache.windowHits != 99)
            throw new AssertionError("Expected 1 win query and 99 hits, got " + cache.windowQueries + "/" + cache.windowHits);
        if (cache.rootQueries != 1 || cache.rootHits != 99)
            throw new AssertionError("Expected 1 root query and 99 hits, got " + cache.rootQueries + "/" + cache.rootHits);
        if (queries[0] != 4)
            throw new AssertionError("Expected 4 X11 queries total, got " + queries[0]);
        if (cache.transformY(0) != 1079 || cache.transformY(1079) != 0)
            throw new AssertionError("Wrong transformY: " + cache.transformY(0) + ", " + cache.transformY(1079));

        // 2. ConfigureNotify updates window size directly with 0 extra window queries and invalidates root.
        winW[0] = 1280;
        winH[0] = 720;
        rootW[0] = 1920;
        rootH[0] = 1080;
        cache.onConfigure(1L, 42L, false, 1280, 720);
        cache.ensureWindow(1L, 42L, false);
        if (cache.windowQueries != 1 || cache.windowWidth() != 1280 || cache.windowHeight() != 720)
            throw new AssertionError("ConfigureNotify should update cache without extra window query");
        cache.ensureRoot(1L, 100L);
        if (cache.rootQueries != 2 || cache.rootWidth() != 1920 || cache.rootHeight() != 1080)
            throw new AssertionError("ConfigureNotify should refresh root geometry");

        // 3. Fullscreen toggle or new window handle invalidates both window and root.
        winW[0] = 1920;
        winH[0] = 1080;
        cache.ensureWindow(1L, 42L, true);
        if (cache.windowQueries != 2 || cache.windowWidth() != 1920 || cache.windowHeight() != 1080)
            throw new AssertionError("Fullscreen toggle must refresh window cache");
        cache.ensureWindow(1L, 99L, true);
        if (cache.windowQueries != 3)
            throw new AssertionError("Window handle change must refresh window cache");

        // 4. FocusIn invalidates everything.
        cache.invalidateAll();
        cache.ensureWindow(1L, 99L, true);
        cache.ensureRoot(1L, 100L);
        if (cache.windowQueries != 4 || cache.rootQueries != 3)
            throw new AssertionError("FocusIn invalidateAll must force refresh");

        // 5. Warp-border math matches LWJGL 2 LinuxMouse.doHandlePointerMotion.
        // Window is 1280x720 at root offset (100, 50) on a 1920x1080 root screen:
        // border = [100, 1380] x [50, 770].
        cache.onConfigure(1L, 42L, false, 1280, 720);
        cache.ensureRoot(1L, 100L);
        if (cache.shouldWarp(500, 400, 400, 350))
            throw new AssertionError("Center point should not trigger warp");
        if (!cache.shouldWarp(105, 400, 5, 350))
            throw new AssertionError("Near left border (< borderLeft+10) must trigger warp");
        if (!cache.shouldWarp(1375, 400, 1275, 350))
            throw new AssertionError("Near right border (> borderRight-10) must trigger warp");
        if (!cache.shouldWarp(500, 55, 400, 5))
            throw new AssertionError("Near top border (< borderTop+10) must trigger warp");
        if (!cache.shouldWarp(500, 765, 400, 715))
            throw new AssertionError("Near bottom border (> borderBottom-10) must trigger warp");
        if (cache.warpCenterX(105, 5) != 640 || cache.warpCenterY(55, 5) != 360)
            throw new AssertionError("Unexpected warp center: "
                    + cache.warpCenterX(105, 5) + "," + cache.warpCenterY(55, 5));

        // Window partially off-screen to the left (winLeft = -200, winRight = 1080 -> border [0, 1080]).
        if (!cache.shouldWarp(5, 400, 205, 350))
            throw new AssertionError("Clipped left screen edge must trigger warp");
        if (cache.warpCenterX(5, 205) != 540)
            throw new AssertionError("Clipped warp centerX mismatch: " + cache.warpCenterX(5, 205));
    }

    private static void testLwjglReflectionContract() throws ReflectiveOperationException {
        ClassLoader cl = LinuxWindowTest.class.getClassLoader();
        Class<?> display = Class.forName("org.lwjgl.opengl.Display", false, cl);
        Class<?> x11 = Class.forName("org.lwjgl.opengl.LinuxDisplay", false, cl);
        Class<?> event = Class.forName("org.lwjgl.opengl.LinuxEvent", false, cl);
        Class<?> mouse = Class.forName("org.lwjgl.opengl.LinuxMouse", false, cl);
        Class<?> keyboard = Class.forName("org.lwjgl.opengl.LinuxKeyboard", false, cl);
        Class<?> globalLock = Class.forName("org.lwjgl.opengl.GlobalLock", false, cl);

        requireField(globalLock, "lock");
        requireMethod(display, "pollDevices");
        requireMethod(x11, "lockAWT");
        requireMethod(x11, "unlockAWT");
        requireMethod(x11, "getDisplay");
        requireMethod(x11, "getWindow");
        requireMethod(x11, "nGetX", long.class, long.class);
        requireMethod(x11, "nGetY", long.class, long.class);
        requireMethod(x11, "nGetWidth", long.class, long.class);
        requireMethod(x11, "nGetHeight", long.class, long.class);
        requireMethod(x11, "shouldWarpPointer");
        requireMethod(x11, "setFocused", boolean.class, int.class);
        for (String f : new String[]{"event_buffer", "delete_atom", "grab", "minimized", "dirty",
                "close_requested", "mouseInside", "resized", "window_x", "window_y",
                "window_width", "window_height", "keyboard", "mouse"}) {
            requireField(x11, f);
        }
        requireMethod(event, "getPending", long.class);
        requireMethod(event, "nextEvent", long.class);
        requireMethod(event, "getWindow");
        requireMethod(event, "filterEvent", long.class);
        requireMethod(event, "getType");
        requireMethod(event, "getFocusDetail");
        requireMethod(event, "getClientFormat");
        requireMethod(event, "getClientData", int.class);
        requireMethod(event, "getClientMessageType");
        requireMethod(event, "getButtonTime");
        requireMethod(event, "getButtonRoot");
        requireMethod(event, "getButtonXRoot");
        requireMethod(event, "getButtonYRoot");
        requireMethod(event, "getButtonX");
        requireMethod(event, "getButtonY");

        requireMethod(mouse, "nGetWindowWidth", long.class, long.class);
        requireMethod(mouse, "nGetWindowHeight", long.class, long.class);
        requireMethod(mouse, "filterEvent", boolean.class, boolean.class, event);
        requireMethod(mouse, "putMouseEventWithCoords",
                byte.class, byte.class, int.class, int.class, int.class, long.class);
        requireMethod(mouse, "doWarpPointer", int.class, int.class);
        for (String f : new String[]{"window", "warp_atom", "last_x", "last_y", "accum_dx", "accum_dy"}) {
            requireField(mouse, f);
        }
        requireMethod(keyboard, "filterEvent", event);
    }

    private static void testVulkanTextureSignatures() throws ReflectiveOperationException {
        requireMethod(Vulkan.class, "glTexImage2D", int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, int.class, IntBuffer.class);
        requireMethod(Vulkan.class, "glTexImage2D", int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, int.class, ByteBuffer.class);
        requireMethod(Vulkan.class, "glTexSubImage2D", int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, int.class, IntBuffer.class);
        if (!LinuxWindow.CACHE)
            throw new AssertionError("LinuxWindow.CACHE should default to true");
    }

    private static void requireField(Class<?> cls, String name) throws ReflectiveOperationException {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
    }

    private static void requireMethod(Class<?> cls, String name, Class<?>... params)
            throws ReflectiveOperationException {
        Method m = cls.getDeclaredMethod(name, params);
        m.setAccessible(true);
    }

    static void run() throws Exception {
        try {
            testWindowGeometryCache();
            testLwjglReflectionContract();
            testVulkanTextureSignatures();
        } catch (Throwable t) {
            if (t instanceof Exception) throw (Exception) t;
            if (t instanceof Error) throw (Error) t;
            throw new RuntimeException(t);
        }
        System.out.println("PASS LinuxWindowTest");
    }

    private LinuxWindowTest() {}
}
