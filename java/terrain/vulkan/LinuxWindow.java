package terrain.vulkan;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.lwjgl.opengl.Display;

/**
 * LWJGL 2 combines input, resize publication and a GL buffer swap in update().
 * The boolean overload only controls input. Use the independent event pump
 * and publish size changes without ever swapping over the Vulkan image.
 *
 * <p>On Linux, LWJGL 2's {@code LinuxMouse.doHandlePointerMotion} issues up to
 * five synchronous {@code XGetWindowAttributes} round-trips per {@code MotionNotify}
 * event (once in {@code transformY} and four times for the warp-border check).
 * When caching is enabled, {@link #poll()} pumps {@code LinuxDisplay}'s event
 * loop directly under {@code GlobalLock} and AWT lock and services pointer motion
 * and warp client messages from cached window/root dimensions updated on
 * {@code ConfigureNotify}, {@code FocusIn}, window handle changes, and fullscreen
 * transitions.
 */
final class LinuxWindow implements NativeWindow {
    static final boolean CACHE = !Boolean.getBoolean("cesium.noWindowCache");

    private static final int BUTTON_PRESS = 4;
    private static final int BUTTON_RELEASE = 5;
    private static final int MOTION_NOTIFY = 6;
    private static final int ENTER_NOTIFY = 7;
    private static final int LEAVE_NOTIFY = 8;
    private static final int FOCUS_IN = 9;
    private static final int FOCUS_OUT = 10;
    private static final int EXPOSE = 12;
    private static final int UNMAP_NOTIFY = 18;
    private static final int MAP_NOTIFY = 19;
    private static final int CONFIGURE_NOTIFY = 22;
    private static final int CLIENT_MESSAGE = 33;

    static final class WindowGeometryCache {
        interface Queries {
            int windowWidth(long display, long window) throws Throwable;
            int windowHeight(long display, long window) throws Throwable;
        }

        private final Queries queries;
        private long cachedDisplay, cachedWindow, cachedRoot;
        private int cachedWinWidth, cachedWinHeight, cachedRootWidth, cachedRootHeight;
        private boolean cachedFullscreen;
        long windowHits, windowQueries, rootHits, rootQueries, motionEvents, warpEvents;

        WindowGeometryCache(Queries queries) { this.queries = queries; }

        void onConfigure(long display, long window, boolean fullscreen, int width, int height) {
            cachedDisplay = display;
            cachedWindow = window;
            cachedFullscreen = fullscreen;
            cachedWinWidth = width;
            cachedWinHeight = height;
            // Invalidate root geometry in case a monitor mode or layout changed.
            cachedRoot = 0;
        }

        void invalidateAll() {
            cachedWindow = 0;
            cachedRoot = 0;
        }

        void ensureWindow(long display, long window, boolean fullscreen) throws Throwable {
            if (display == cachedDisplay && window == cachedWindow && fullscreen == cachedFullscreen
                    && cachedWinWidth > 0 && cachedWinHeight > 0) {
                ++windowHits;
                return;
            }
            cachedWinWidth = queries.windowWidth(display, window);
            cachedWinHeight = queries.windowHeight(display, window);
            cachedDisplay = display;
            cachedWindow = window;
            cachedFullscreen = fullscreen;
            cachedRoot = 0;
            ++windowQueries;
        }

        void ensureRoot(long display, long root) throws Throwable {
            if (display == cachedDisplay && root == cachedRoot
                    && cachedRootWidth > 0 && cachedRootHeight > 0) {
                ++rootHits;
                return;
            }
            cachedRootWidth = queries.windowWidth(display, root);
            cachedRootHeight = queries.windowHeight(display, root);
            cachedDisplay = display;
            cachedRoot = root;
            ++rootQueries;
        }

        int windowWidth() { return cachedWinWidth; }
        int windowHeight() { return cachedWinHeight; }
        int rootWidth() { return cachedRootWidth; }
        int rootHeight() { return cachedRootHeight; }
        int transformY(int y) { return cachedWinHeight - 1 - y; }

        /** Exact match of LWJGL 2 LinuxMouse.doHandlePointerMotion warp-border check. */
        boolean shouldWarp(int xRoot, int yRoot, int x, int y) {
            int winLeft = xRoot - x;
            int winTop = yRoot - y;
            int borderLeft = Math.max(0, winLeft);
            int borderTop = Math.max(0, winTop);
            int borderRight = Math.min(cachedRootWidth, winLeft + cachedWinWidth);
            int borderBottom = Math.min(cachedRootHeight, winTop + cachedWinHeight);
            return xRoot < borderLeft + 10 || yRoot < borderTop + 10
                    || xRoot > borderRight - 10 || yRoot > borderBottom - 10;
        }

        int warpCenterX(int xRoot, int x) {
            int winLeft = xRoot - x;
            int borderLeft = Math.max(0, winLeft);
            int borderRight = Math.min(cachedRootWidth, winLeft + cachedWinWidth);
            return (borderRight - borderLeft) / 2;
        }

        int warpCenterY(int yRoot, int y) {
            int winTop = yRoot - y;
            int borderTop = Math.max(0, winTop);
            int borderBottom = Math.min(cachedRootHeight, winTop + cachedWinHeight);
            return (borderBottom - borderTop) / 2;
        }
    }

    private final Object implementation;
    private final Method display, window, resized, width, height;
    private final Field changed, displayWidth, displayHeight;

    private boolean fastPump;
    private Object globalLock;
    private Object eventBuffer;
    private WindowGeometryCache geometry;

    private MethodHandle pollDevices;
    private MethodHandle lockAWT, unlockAWT;
    private MethodHandle getDisplayMH, getWindowMH;
    private MethodHandle nGetX, nGetY, nGetWidth, nGetHeight;
    private MethodHandle shouldWarpPointer, setFocused;
    private MethodHandle getGrab, getMouse, getKeyboard, getDeleteAtom;
    private MethodHandle setDirty, setMinimized, setCloseRequested, setMouseInside, setResized;
    private MethodHandle setWindowX, setWindowY, getWindowWidth, setWindowWidth, getWindowHeight, setWindowHeight;

    private MethodHandle eventGetPending, eventNext, eventGetWindow, eventFilter, eventGetType;
    private MethodHandle eventGetFocusDetail, eventGetClientFormat, eventGetClientData, eventGetClientMessageType;
    private MethodHandle eventGetButtonTime, eventGetButtonRoot, eventGetButtonXRoot, eventGetButtonYRoot;
    private MethodHandle eventGetButtonX, eventGetButtonY;

    private MethodHandle mouseGetWinWidth, mouseGetWinHeight, mouseFilter, mousePutEvent, mouseDoWarp;
    private MethodHandle mouseGetWindow, mouseGetWarpAtom;
    private MethodHandle mouseGetLastX, mouseSetLastX, mouseGetLastY, mouseSetLastY;
    private MethodHandle mouseGetAccumDx, mouseSetAccumDx, mouseGetAccumDy, mouseSetAccumDy;
    private MethodHandle keyboardFilter;

    LinuxWindow() throws ReflectiveOperationException {
        if (Display.getParent() != null) throw new IllegalStateException("Embedded display");
        Class<?> x11 = Class.forName("org.lwjgl.opengl.LinuxDisplay");
        implementation = x11.cast(field(Display.class, "display_impl").get(null));
        window = method(x11, "getWindow");
        display = method(x11, "getDisplay");
        resized = method(x11, "wasResized");
        width = method(x11, "getWidth");
        height = method(x11, "getHeight");
        changed = field(Display.class, "window_resized");
        displayWidth = field(Display.class, "width");
        displayHeight = field(Display.class, "height");
        if (CACHE) {
            try {
                initFastPump(x11);
                fastPump = true;
            } catch (ReflectiveOperationException e) {
                System.err.println("[Cesium] X11 mouse geometry cache unavailable, using stock LWJGL poll: " + e);
            }
        }
    }

    private void initFastPump(Class<?> x11) throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        Class<?> eventClass = Class.forName("org.lwjgl.opengl.LinuxEvent");
        Class<?> mouseClass = Class.forName("org.lwjgl.opengl.LinuxMouse");
        Class<?> kbClass = Class.forName("org.lwjgl.opengl.LinuxKeyboard");
        globalLock = field(Class.forName("org.lwjgl.opengl.GlobalLock"), "lock").get(null);
        pollDevices = lookup.unreflect(method(Display.class, "pollDevices"));

        lockAWT = lookup.unreflect(method(x11, "lockAWT"));
        unlockAWT = lookup.unreflect(method(x11, "unlockAWT"));
        getDisplayMH = lookup.unreflect(display);
        getWindowMH = lookup.unreflect(window);
        nGetX = lookup.unreflect(method(x11, "nGetX", long.class, long.class));
        nGetY = lookup.unreflect(method(x11, "nGetY", long.class, long.class));
        nGetWidth = lookup.unreflect(method(x11, "nGetWidth", long.class, long.class));
        nGetHeight = lookup.unreflect(method(x11, "nGetHeight", long.class, long.class));

        shouldWarpPointer = lookup.unreflect(method(x11, "shouldWarpPointer")).bindTo(implementation);
        setFocused = lookup.unreflect(method(x11, "setFocused", boolean.class, int.class)).bindTo(implementation);
        getGrab = lookup.unreflectGetter(field(x11, "grab")).bindTo(implementation);
        getMouse = lookup.unreflectGetter(field(x11, "mouse")).bindTo(implementation)
                .asType(MethodType.methodType(Object.class));
        getKeyboard = lookup.unreflectGetter(field(x11, "keyboard")).bindTo(implementation)
                .asType(MethodType.methodType(Object.class));
        getDeleteAtom = lookup.unreflectGetter(field(x11, "delete_atom")).bindTo(implementation);
        setDirty = lookup.unreflectSetter(field(x11, "dirty")).bindTo(implementation);
        setMinimized = lookup.unreflectSetter(field(x11, "minimized")).bindTo(implementation);
        setCloseRequested = lookup.unreflectSetter(field(x11, "close_requested")).bindTo(implementation);
        setMouseInside = lookup.unreflectSetter(field(x11, "mouseInside")).bindTo(implementation);
        setResized = lookup.unreflectSetter(field(x11, "resized")).bindTo(implementation);
        setWindowX = lookup.unreflectSetter(field(x11, "window_x")).bindTo(implementation);
        setWindowY = lookup.unreflectSetter(field(x11, "window_y")).bindTo(implementation);
        getWindowWidth = lookup.unreflectGetter(field(x11, "window_width")).bindTo(implementation);
        setWindowWidth = lookup.unreflectSetter(field(x11, "window_width")).bindTo(implementation);
        getWindowHeight = lookup.unreflectGetter(field(x11, "window_height")).bindTo(implementation);
        setWindowHeight = lookup.unreflectSetter(field(x11, "window_height")).bindTo(implementation);

        eventBuffer = field(x11, "event_buffer").get(implementation);
        eventGetPending = lookup.unreflect(method(eventClass, "getPending", long.class));
        eventNext = lookup.unreflect(method(eventClass, "nextEvent", long.class)).bindTo(eventBuffer);
        eventGetWindow = lookup.unreflect(method(eventClass, "getWindow")).bindTo(eventBuffer);
        eventFilter = lookup.unreflect(method(eventClass, "filterEvent", long.class)).bindTo(eventBuffer);
        eventGetType = lookup.unreflect(method(eventClass, "getType")).bindTo(eventBuffer);
        eventGetFocusDetail = lookup.unreflect(method(eventClass, "getFocusDetail")).bindTo(eventBuffer);
        eventGetClientFormat = lookup.unreflect(method(eventClass, "getClientFormat")).bindTo(eventBuffer);
        eventGetClientData = lookup.unreflect(method(eventClass, "getClientData", int.class)).bindTo(eventBuffer);
        eventGetClientMessageType = lookup.unreflect(method(eventClass, "getClientMessageType")).bindTo(eventBuffer);
        eventGetButtonTime = lookup.unreflect(method(eventClass, "getButtonTime")).bindTo(eventBuffer);
        eventGetButtonRoot = lookup.unreflect(method(eventClass, "getButtonRoot")).bindTo(eventBuffer);
        eventGetButtonXRoot = lookup.unreflect(method(eventClass, "getButtonXRoot")).bindTo(eventBuffer);
        eventGetButtonYRoot = lookup.unreflect(method(eventClass, "getButtonYRoot")).bindTo(eventBuffer);
        eventGetButtonX = lookup.unreflect(method(eventClass, "getButtonX")).bindTo(eventBuffer);
        eventGetButtonY = lookup.unreflect(method(eventClass, "getButtonY")).bindTo(eventBuffer);

        mouseGetWinWidth = lookup.unreflect(method(mouseClass, "nGetWindowWidth", long.class, long.class));
        mouseGetWinHeight = lookup.unreflect(method(mouseClass, "nGetWindowHeight", long.class, long.class));
        mouseFilter = lookup.unreflect(method(mouseClass, "filterEvent", boolean.class, boolean.class, eventClass))
                .asType(MethodType.methodType(boolean.class, Object.class, boolean.class, boolean.class, Object.class));
        mousePutEvent = lookup.unreflect(method(mouseClass, "putMouseEventWithCoords",
                        byte.class, byte.class, int.class, int.class, int.class, long.class))
                .asType(MethodType.methodType(void.class, Object.class, byte.class, byte.class,
                        int.class, int.class, int.class, long.class));
        mouseDoWarp = lookup.unreflect(method(mouseClass, "doWarpPointer", int.class, int.class))
                .asType(MethodType.methodType(void.class, Object.class, int.class, int.class));
        mouseGetWindow = lookup.unreflectGetter(field(mouseClass, "window"))
                .asType(MethodType.methodType(long.class, Object.class));
        mouseGetWarpAtom = lookup.unreflectGetter(field(mouseClass, "warp_atom"))
                .asType(MethodType.methodType(long.class, Object.class));
        mouseGetLastX = lookup.unreflectGetter(field(mouseClass, "last_x"))
                .asType(MethodType.methodType(int.class, Object.class));
        mouseSetLastX = lookup.unreflectSetter(field(mouseClass, "last_x"))
                .asType(MethodType.methodType(void.class, Object.class, int.class));
        mouseGetLastY = lookup.unreflectGetter(field(mouseClass, "last_y"))
                .asType(MethodType.methodType(int.class, Object.class));
        mouseSetLastY = lookup.unreflectSetter(field(mouseClass, "last_y"))
                .asType(MethodType.methodType(void.class, Object.class, int.class));
        mouseGetAccumDx = lookup.unreflectGetter(field(mouseClass, "accum_dx"))
                .asType(MethodType.methodType(int.class, Object.class));
        mouseSetAccumDx = lookup.unreflectSetter(field(mouseClass, "accum_dx"))
                .asType(MethodType.methodType(void.class, Object.class, int.class));
        mouseGetAccumDy = lookup.unreflectGetter(field(mouseClass, "accum_dy"))
                .asType(MethodType.methodType(int.class, Object.class));
        mouseSetAccumDy = lookup.unreflectSetter(field(mouseClass, "accum_dy"))
                .asType(MethodType.methodType(void.class, Object.class, int.class));

        keyboardFilter = lookup.unreflect(method(kbClass, "filterEvent", eventClass))
                .asType(MethodType.methodType(boolean.class, Object.class, Object.class));

        geometry = new WindowGeometryCache(new WindowGeometryCache.Queries() {
            @Override
            public int windowWidth(long dpy, long win) throws Throwable {
                return (int) mouseGetWinWidth.invokeExact(dpy, win);
            }

            @Override
            public int windowHeight(long dpy, long win) throws Throwable {
                return (int) mouseGetWinHeight.invokeExact(dpy, win);
            }
        });
    }

    private static Method method(Class<?> type, String name, Class<?>... params) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, params);
        method.setAccessible(true);
        return method;
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @Override public long display() throws ReflectiveOperationException { return (Long) display.invoke(null); }
    @Override public long handle() throws ReflectiveOperationException { return (Long) window.invoke(null); }

    @Override public void report() {
        if (geometry != null) {
            System.out.println("[Cesium] window cache motion=" + geometry.motionEvents
                    + " warps=" + geometry.warpEvents
                    + " winHits=" + geometry.windowHits + " winQueries=" + geometry.windowQueries
                    + " rootHits=" + geometry.rootHits + " rootQueries=" + geometry.rootQueries);
        }
    }

    private void handleMotionCached(long dpy, boolean fullscreen, Object mouse, boolean grab, boolean warp)
            throws Throwable {
        long nanos = (long) eventGetButtonTime.invokeExact() * 1_000_000L;
        long root = (long) eventGetButtonRoot.invokeExact();
        int xRoot = (int) eventGetButtonXRoot.invokeExact();
        int yRoot = (int) eventGetButtonYRoot.invokeExact();
        int x = (int) eventGetButtonX.invokeExact();
        int y = (int) eventGetButtonY.invokeExact();
        long mouseWin = (long) mouseGetWindow.invokeExact(mouse);

        geometry.ensureWindow(dpy, mouseWin, fullscreen);
        ++geometry.motionEvents;
        int transformedY = geometry.transformY(y);
        int lastX = (int) mouseGetLastX.invokeExact(mouse);
        int lastY = (int) mouseGetLastY.invokeExact(mouse);
        int dx = x - lastX;
        int dy = transformedY - lastY;
        if (dx != 0 || dy != 0) {
            int accumDx = (int) mouseGetAccumDx.invokeExact(mouse);
            int accumDy = (int) mouseGetAccumDy.invokeExact(mouse);
            mouseSetAccumDx.invokeExact(mouse, accumDx + dx);
            mouseSetAccumDy.invokeExact(mouse, accumDy + dy);
            mouseSetLastX.invokeExact(mouse, x);
            mouseSetLastY.invokeExact(mouse, transformedY);
            if (grab) {
                mousePutEvent.invokeExact(mouse, (byte) -1, (byte) 0, dx, dy, 0, nanos);
            } else {
                mousePutEvent.invokeExact(mouse, (byte) -1, (byte) 0, x, transformedY, 0, nanos);
            }
        }
        if (!warp) return;

        geometry.ensureRoot(dpy, root);
        if (geometry.shouldWarp(xRoot, yRoot, x, y)) {
            int centerX = geometry.warpCenterX(xRoot, x);
            int centerY = geometry.warpCenterY(yRoot, y);
            mouseDoWarp.invokeExact(mouse, centerX, centerY);
        }
    }

    private boolean handleMouseEvent(long dpy, boolean fullscreen, Object mouse) throws Throwable {
        int type = (int) eventGetType.invokeExact();
        if (type == MOTION_NOTIFY) {
            boolean grab = (boolean) getGrab.invokeExact();
            boolean warp = (boolean) shouldWarpPointer.invokeExact();
            handleMotionCached(dpy, fullscreen, mouse, grab, warp);
            return true;
        }
        if (type == CLIENT_MESSAGE) {
            long msgType = (long) eventGetClientMessageType.invokeExact();
            long warpAtom = (long) mouseGetWarpAtom.invokeExact(mouse);
            if (msgType == warpAtom) {
                long mouseWin = (long) mouseGetWindow.invokeExact(mouse);
                geometry.ensureWindow(dpy, mouseWin, fullscreen);
                ++geometry.warpEvents;
                int x = (int) eventGetClientData.invokeExact(0);
                int y = (int) eventGetClientData.invokeExact(1);
                mouseSetLastX.invokeExact(mouse, x);
                mouseSetLastY.invokeExact(mouse, geometry.transformY(y));
                return true;
            }
            return false;
        }
        if (type != BUTTON_PRESS && type != BUTTON_RELEASE) return false;
        boolean grab = (boolean) getGrab.invokeExact();
        boolean warp = (boolean) shouldWarpPointer.invokeExact();
        return (boolean) mouseFilter.invokeExact(mouse, grab, warp, eventBuffer);
    }

    private void processEventsCached(boolean fullscreen) throws Throwable {
        long dpy = (long) getDisplayMH.invokeExact();
        while ((int) eventGetPending.invokeExact(dpy) > 0) {
            eventNext.invokeExact(dpy);
            long eventWindow = (long) eventGetWindow.invokeExact();
            long curWin = (long) getWindowMH.invokeExact();
            if (eventWindow != curWin) continue;
            if ((boolean) eventFilter.invokeExact(eventWindow)) continue;
            Object mouse = getMouse.invokeExact();
            if (mouse != null && handleMouseEvent(dpy, fullscreen, mouse)) continue;
            Object kb = getKeyboard.invokeExact();
            if (kb != null && (boolean) keyboardFilter.invokeExact(kb, eventBuffer)) continue;
            switch ((int) eventGetType.invokeExact()) {
                case ENTER_NOTIFY:
                    setMouseInside.invokeExact(true);
                    break;
                case LEAVE_NOTIFY:
                    setMouseInside.invokeExact(false);
                    break;
                case FOCUS_IN:
                    setFocused.invokeExact(true, (int) eventGetFocusDetail.invokeExact());
                    geometry.invalidateAll();
                    break;
                case FOCUS_OUT:
                    setFocused.invokeExact(false, (int) eventGetFocusDetail.invokeExact());
                    break;
                case EXPOSE:
                    setDirty.invokeExact(true);
                    break;
                case UNMAP_NOTIFY:
                    setDirty.invokeExact(true);
                    setMinimized.invokeExact(true);
                    break;
                case MAP_NOTIFY:
                    setDirty.invokeExact(true);
                    setMinimized.invokeExact(false);
                    break;
                case CONFIGURE_NOTIFY: {
                    int x = (int) nGetX.invokeExact(dpy, curWin);
                    int y = (int) nGetY.invokeExact(dpy, curWin);
                    int w = (int) nGetWidth.invokeExact(dpy, curWin);
                    int h = (int) nGetHeight.invokeExact(dpy, curWin);
                    setWindowX.invokeExact(x);
                    setWindowY.invokeExact(y);
                    int oldW = (int) getWindowWidth.invokeExact();
                    int oldH = (int) getWindowHeight.invokeExact();
                    if (oldW != w || oldH != h) {
                        setResized.invokeExact(true);
                        setWindowWidth.invokeExact(w);
                        setWindowHeight.invokeExact(h);
                    }
                    geometry.onConfigure(dpy, curWin, fullscreen, w, h);
                    break;
                }
                case CLIENT_MESSAGE:
                    if ((int) eventGetClientFormat.invokeExact() == 32
                            && (long) ((int) eventGetClientData.invokeExact(0)) == (long) getDeleteAtom.invokeExact()) {
                        setCloseRequested.invokeExact(true);
                    }
                    break;
                default:
                    break;
            }
        }
    }

    private void fastProcessMessages(boolean fullscreen) {
        try {
            synchronized (globalLock) {
                if (!Display.isCreated()) throw new IllegalStateException("Display not created");
                lockAWT.invokeExact();
                try {
                    processEventsCached(fullscreen);
                } finally {
                    unlockAWT.invokeExact();
                }
            }
            pollDevices.invokeExact();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot pump LWJGL display events", t);
        }
    }

    @Override public void poll() throws ReflectiveOperationException {
        boolean fullscreen = Display.isFullscreen();
        if (fastPump && Display.getParent() == null) {
            fastProcessMessages(fullscreen);
        } else {
            Display.processMessages();
        }
        boolean resize = !fullscreen && (Boolean) resized.invoke(implementation);
        if (resize) {
            displayWidth.setInt(null, (Integer) width.invoke(implementation));
            displayHeight.setInt(null, (Integer) height.invoke(implementation));
        }
        changed.setBoolean(null, resize);
    }
}
