package terrain.vulkan;

/** The LWJGL 2 window that Vulkan presents to, without LWJGL's GL buffer swap. */
interface NativeWindow {
    /** The X11 Display*, or the HINSTANCE that registered the Win32 window class. */
    long display() throws ReflectiveOperationException;
    /** The X11 Window or HWND. LWJGL replaces it on some mode changes. */
    long handle() throws ReflectiveOperationException;
    /** Pumps input and publishes size changes like Display.update(), without the swap. */
    void poll() throws ReflectiveOperationException;
    void report();

    static NativeWindow current() throws ReflectiveOperationException {
        return terrain.client.NativeBridge.WINDOWS ? new WindowsWindow() : new LinuxWindow();
    }
}
