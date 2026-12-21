package terrain.vulkan;

import java.lang.reflect.Modifier;

/** WindowsWindow reflects into LWJGL 2's Win32 display, which this host can only inspect. */
final class WindowsWindowTest {
    static void run() throws ReflectiveOperationException {
        ClassLoader loader = WindowsWindowTest.class.getClassLoader();
        Class<?> display = Class.forName("org.lwjgl.opengl.Display", false, loader);
        Class<?> win32 = Class.forName("org.lwjgl.opengl.WindowsDisplay", false, loader);
        for (String name : new String[] {"display_impl", "window_resized", "width", "height"})
            WindowsWindow.field(display, name);
        require(WindowsWindow.method(win32, "getHwnd").getReturnType() == long.class, "getHwnd");
        require(Modifier.isStatic(WindowsWindow.method(win32, "getDllInstance").getModifiers()), "getDllInstance");
        require(WindowsWindow.method(win32, "wasResized").getReturnType() == boolean.class, "wasResized");
        WindowsWindow.method(win32, "getWidth");
        WindowsWindow.method(win32, "getHeight");
        System.out.println("PASS WindowsWindowTest");
    }

    private static void require(boolean ok, String what) {
        if (!ok) throw new AssertionError("LWJGL WindowsDisplay." + what);
    }

    private WindowsWindowTest() {}
}
