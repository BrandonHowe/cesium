package terrain.vulkan;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.lwjgl.opengl.Display;

/**
 * LWJGL 2's WindowsDisplay. Display.processMessages() runs its message pump
 * without SwapBuffers, so only the size publication of Display.update() is
 * repeated here, as LinuxWindow does on X11.
 */
final class WindowsWindow implements NativeWindow {
    private final Object implementation;
    private final Method hwnd, instance, resized, width, height;
    private final Field changed, displayWidth, displayHeight;

    WindowsWindow() throws ReflectiveOperationException {
        if (Display.getParent() != null) throw new IllegalStateException("Embedded display");
        Class<?> win32 = Class.forName("org.lwjgl.opengl.WindowsDisplay");
        implementation = win32.cast(field(Display.class, "display_impl").get(null));
        hwnd = method(win32, "getHwnd");
        instance = method(win32, "getDllInstance");
        resized = method(win32, "wasResized");
        width = method(win32, "getWidth");
        height = method(win32, "getHeight");
        changed = field(Display.class, "window_resized");
        displayWidth = field(Display.class, "width");
        displayHeight = field(Display.class, "height");
    }

    static Method method(Class<?> type, String name, Class<?>... params) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, params);
        method.setAccessible(true);
        return method;
    }

    static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @Override public long display() throws ReflectiveOperationException { return (Long) instance.invoke(null); }
    @Override public long handle() throws ReflectiveOperationException { return (Long) hwnd.invoke(implementation); }
    @Override public void report() {}

    @Override public void poll() throws ReflectiveOperationException {
        boolean fullscreen = Display.isFullscreen();
        Display.processMessages();
        boolean resize = !fullscreen && (Boolean) resized.invoke(implementation);
        if (resize) {
            displayWidth.setInt(null, (Integer) width.invoke(implementation));
            displayHeight.setInt(null, (Integer) height.invoke(implementation));
        }
        changed.setBoolean(null, resize);
    }
}
