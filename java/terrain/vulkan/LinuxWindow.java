package terrain.vulkan;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.lwjgl.opengl.Display;

/**
 * LWJGL 2 combines input, resize publication and a GL buffer swap in update().
 * The boolean overload only controls input. Use the independent event pump
 * and publish size changes without ever swapping over the Vulkan image.
 */
final class LinuxWindow {
    private final Object implementation;
    private final Method display, window, resized, width, height;
    private final Field changed, displayWidth, displayHeight;

    LinuxWindow() throws ReflectiveOperationException {
        if (Display.getParent() != null) throw new IllegalStateException("Embedded display");
        Class<?> x11 = Class.forName("org.lwjgl.opengl.LinuxDisplay");
        implementation = x11.cast(field("display_impl").get(null));
        window = method(x11, "getWindow");
        display = method(x11, "getDisplay");
        resized = method(x11, "wasResized");
        width = method(x11, "getWidth");
        height = method(x11, "getHeight");
        changed = field("window_resized");
        displayWidth = field("width");
        displayHeight = field("height");
    }

    private static Method method(Class<?> type, String name) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name);
        method.setAccessible(true);
        return method;
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = Display.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    long display() throws ReflectiveOperationException { return (Long) display.invoke(null); }
    long handle() throws ReflectiveOperationException { return (Long) window.invoke(null); }

    void poll() throws ReflectiveOperationException {
        Display.processMessages();
        boolean resize = !Display.isFullscreen() && (Boolean) resized.invoke(implementation);
        if (resize) {
            displayWidth.setInt(null, (Integer) width.invoke(implementation));
            displayHeight.setInt(null, (Integer) height.invoke(implementation));
        }
        changed.setBoolean(null, resize);
    }
}
