package terrain.client;

import java.awt.AWTException;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Locale;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.Display;
import org.lwjgl.input.Keyboard;

/** Test-only readback from the native render target, with no compile-time dependency on the renderer. */
final class FrameAudit {
    static final boolean VULKAN = Boolean.getBoolean("nativeterrain.vulkan")
            && !Boolean.getBoolean("terrain.expectFallback");
    static final boolean DUAL = VULKAN && Boolean.getBoolean("nativeterrain.audit");

    private static final StringBuilder effectErrors = new StringBuilder();
    private FrameAudit() {}

    static void verifyEffects() {
        if (effectErrors.length() > 0) throw new AssertionError("Vulkan effects differ from OpenGL" + effectErrors);
    }

    static ByteBuffer read(int w, int h, int format) {
        ByteBuffer out = BufferUtils.createByteBuffer(w * h * 4);
        try {
            Class<?> vk = Class.forName("terrain.vulkan.Vulkan");
            if (!(Boolean) vk.getMethod("active").invoke(null)) throw new AssertionError("Vulkan inactive");
            vk.getMethod("read", int.class, int.class, int.class, int.class, int.class, ByteBuffer.class)
                    .invoke(null, 0, 0, w, h, format, out);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Vulkan readback failed", e);
        }
        return out;
    }

    private static void save(String label, ByteBuffer pixels, int w, int h) {
        String root = System.getProperty("terrain.capture", "");
        if (root.isEmpty()) return;
        File folder = new File(root);
        if (!folder.isDirectory() && !folder.mkdirs()) throw new AssertionError("Cannot create audit directory");
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                int p = 4 * (y * w + x);
                image.setRGB(x, h-1-y, ((pixels.get(p) & 255) << 16) | ((pixels.get(p+1) & 255) << 8)
                        | (pixels.get(p+2) & 255));
            }
        }
        try {
            ImageIO.write(image, "png", new File(folder, label + ".png"));
        } catch (IOException e) {
            throw new AssertionError("Failed to save audit", e);
        }
    }

    // Read each renderer's actual output, including hand and HUD. These
    // launches never enter a timed lap or enable the reference renderer.
    static void screenshot(String label, int w, int h) {
        ByteBuffer pixels;
        if (VULKAN) pixels = read(w, h, GL11.GL_RGBA);
        else {
            pixels = BufferUtils.createByteBuffer(w * h * 4);
            GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
        }
        if (Boolean.getBoolean("terrain.expectShader") && label.equals("plaza-480")) {
            // This point is clear blue sky in the island route. The test
            // shader swaps the red and blue channels before presentation.
            int at = ((h - 1 - h / 27) * w + w / 6) * 4;
            if ((pixels.get(at) & 255) < (pixels.get(at + 2) & 255) + 40)
                throw new AssertionError("Expected test shader colors");
            System.out.println("NT_TEST shader color swap passed");
        }
        save(label, pixels, w, h);
        System.out.println("NT_TEST screenshot=" + label + " size=" + w + "x" + h);
    }

    static void check(String label) {
        if (!VULKAN) return;
        Minecraft mc = Minecraft.func_71410_x();
        int w = mc.field_71443_c, h = mc.field_71440_d;
        ByteBuffer vk = read(w, h, GL11.GL_RGBA);
        int high = 0, low = 255;
        for (int i = 0; i < vk.capacity(); i += 4) {
            for (int c = 0; c < 3; ++c) {
                high = Math.max(high, vk.get(i+c) & 255);
                low = Math.min(low, vk.get(i+c) & 255);
            }
        }
        if (high - low < 10) throw new AssertionError("Blank Vulkan frame " + label);
        if (!DUAL) return;
        ByteBuffer gl = BufferUtils.createByteBuffer(w * h * 4);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, gl);
        int large = 0, changed = 0;
        long error = 0;
        for (int i = 0; i < gl.capacity(); i += 4) {
            int max = 0;
            for (int c = 0; c < 3; ++c) {
                int delta = Math.abs((gl.get(i+c) & 255) - (vk.get(i+c) & 255));
                error += delta;
                max = Math.max(max, delta);
            }
            if (max > 0) changed++;
            if (max > 12) large++;
        }
        save(label + "-gl", gl, w, h);
        save(label + "-vk", vk, w, h);
        System.out.printf(Locale.ROOT, "NT_TEST image capture=%s pixels=%d changed=%d large=%d mae=%.4f%n",
                label, w * h, changed, large, error / (3.0 * w * h));
        // Allow sub-pixel edge differences and blend rounding. Reject a missed
        // model, bad fog or incorrect viewport even when the frame is nonblank.
        // The palette filters quantize entire blocks when individual input
        // channels move by a single code point. Keep the mean-error bound.
        boolean palette = label.equals("effect-creeper") || label.equals("effect-green")
                || label.equals("effect-bits") || label.equals("effect-notch");
        if (large > w * h / (palette ? 64 : 500) || error > 0.25 * (3.0 * w * h)) {
            if (label.equals("effect-notch") && matchesDither(vk, gl, w, h)) return;
            if (label.startsWith("effect-")) effectErrors.append(" ").append(label);
            else throw new AssertionError("Vulkan image differs from OpenGL in " + label);
        }
    }

    // Zink on NVK loses most of the Notch dither. Both llvmpipe and Vulkan
    // retain it. Check the difference against the actual auxiliary texture,
    // keeping the edge tolerance and limiting changes to one palette step.
    private static boolean matchesDither(ByteBuffer vk, ByteBuffer gl, int w, int h) {
        BufferedImage pattern;
        ResourceLocation path = new ResourceLocation("textures/effect/dither.png");
        try (InputStream data = Minecraft.func_71410_x().func_110442_L().func_110536_a(path).func_110527_b()) {
            pattern = ImageIO.read(data);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        if (pattern.getWidth() != 4 || pattern.getHeight() != 4) return false;
        double[] sums = new double[16];
        int[] counts = new int[16];
        int outside = 0;
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                int cell = ((y >> 1) & 3) * 4 + ((x >> 1) & 3);
                counts[cell]++;
                boolean over = false;
                for (int c = 0; c < 3; ++c) {
                    int i = (y * w + x) * 4 + c;
                    int change = (vk.get(i) & 255) - (gl.get(i) & 255);
                    sums[cell] += change;
                    over |= Math.abs(change) > (c == 2 ? 66 : 34);
                }
                if (over) outside++;
            }
        }
        double a = 0, b = 0, aa = 0, bb = 0, ab = 0;
        for (int i = 0; i < 16; ++i) {
            double expected = pattern.getRGB(i % 4, i / 4) & 255;
            double measured = sums[i] / counts[i];
            a += expected;
            b += measured;
            aa += expected * expected;
            bb += measured * measured;
            ab += expected * measured;
        }
        double r = (16 * ab - a * b) / Math.sqrt((16 * aa - a * a) * (16 * bb - b * b));
        System.out.printf(Locale.ROOT, "NT_TEST dither correlation=%.4f outside=%d%n", r, outside);
        return r > 0.92 && outside <= w * h / 500;
    }

    private static Robot keyboard, captureKey;
    private static boolean keyShot;
    private static boolean pressed, released;

    static void input(int frame) {
        if (!Boolean.getBoolean("terrain.isolatedTest")) throw new AssertionError("Not a private display");
        if (frame == 5) {
            try {
                captureKey = new Robot();
                captureKey.keyPress(KeyEvent.VK_F2);
            } catch (AWTException e) {
                throw new AssertionError(e);
            }
        }
        if (keyboard != null) {
            if (!pressed && Keyboard.isKeyDown(Keyboard.KEY_F7)) {
                pressed = true;
                keyboard.keyRelease(KeyEvent.VK_F7);
            } else if (pressed && !Keyboard.isKeyDown(Keyboard.KEY_F7)) {
                keyboard = null;
                released = true;
                System.out.println("NT_TEST keyboard press/release passed");
            }
        }
        if (frame >= 20 && !keyShot) {
            File folder = new File(Minecraft.func_71410_x().field_71412_D, "screenshots");
            File[] png = folder.listFiles((dir, file) -> file.endsWith(".png"));
            if (png == null || png.length == 0) throw new AssertionError("F2 did not save a screenshot");
            System.out.println("NT_TEST F2 key captured in isolated game");
            keyShot = true;
        }
        if (frame >= 20 && !released) {
            if (keyboard != null) keyboard.keyRelease(KeyEvent.VK_F7);
            throw new AssertionError("Input did not reach LWJGL");
        }
    }

    private static void window(ByteBuffer vk, int w, int h) {
        if (!Boolean.getBoolean("terrain.isolatedTest")) throw new AssertionError("Not a private display");
        try {
            Robot robot = new Robot();
            Rectangle area = new Rectangle(Display.getX(), Display.getY(), w, h);
            int mismatch = w * h;
            for (int attempt = 0; attempt < 10; ++attempt) {
                robot.delay(20);
                BufferedImage image = robot.createScreenCapture(area);
                mismatch = 0;
                for (int y = 0; y < h; ++y) {
                    for (int x = 0; x < w; ++x) {
                        int p = ((h-y-1)*w+x)*4;
                        int rgb = (vk.get(p) & 255) << 16 | (vk.get(p+1) & 255) << 8 | (vk.get(p+2) & 255);
                        if ((image.getRGB(x, y) & 0xffffff) != rgb) mismatch++;
                    }
                }
                if (mismatch == 0) break;
                if (attempt == 9 && !System.getProperty("terrain.capture", "").isEmpty())
                    ImageIO.write(image, "png", new File(System.getProperty("terrain.capture"), "window.png"));
            }
            System.out.println("NT_TEST X11 mismatch=" + mismatch + " window=" + area);
            if (mismatch != 0) throw new AssertionError("The X11 window differs from the Vulkan frame");
            // The harness has a dedicated X server in its own mount namespace.
            keyboard = robot;
            robot.keyPress(KeyEvent.VK_F7);
        } catch (AWTException | IOException e) {
            throw new AssertionError("Could not capture private window", e);
        }
    }

    static void screenshot() {
        captureKey.keyRelease(KeyEvent.VK_F2);
        Minecraft mc = Minecraft.func_71410_x();
        int w = mc.field_71443_c, h = mc.field_71440_d;
        ByteBuffer vk = read(w, h, GL11.GL_RGBA);
        window(vk, w, h);
        File folder = new File(System.getProperty("java.io.tmpdir"));
        String name = "terrain-frame.png";
        ScreenShotHelper.func_148259_a(folder, name, w, h, mc.func_147110_a());
        try {
            BufferedImage png = ImageIO.read(new File(new File(folder, "screenshots"), name));
            if (png.getWidth() != w || png.getHeight() != h) throw new AssertionError("Wrong screenshot dimensions");
            int bright = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p = ((h-y-1)*w+x)*4;
                    int rgb = (vk.get(p) & 255) << 16 | (vk.get(p+1) & 255) << 8 | (vk.get(p+2) & 255);
                    if ((png.getRGB(x, y) & 0xffffff) != rgb) throw new AssertionError("F2 differs at " + x + "," + y);
                    if (rgb != 0) bright++;
                }
            }
            if (bright < w * h / 10) throw new AssertionError("Blank F2 capture");
            System.out.println("NT_TEST F2 matches Vulkan pixels=" + (w*h));
        } catch (IOException e) {
            throw new AssertionError("Screenshot not saved", e);
        }
    }

    // Exercise the main attachment after the HUD. The following frame
    // clears it again. Restore GL state behind GlStateManager's cache.
    static void depthClears() {
        GL11.glPushAttrib(GL11.GL_SCISSOR_BIT | GL11.GL_DEPTH_BUFFER_BIT);
        try {
            java.lang.reflect.Method clear = Class.forName("terrain.vulkan.Vulkan").getMethod("glClear", int.class);
            GL11.glDepthMask(true);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glClearDepth(.25);
            clear.invoke(null, GL11.GL_DEPTH_BUFFER_BIT);
            GL11.glDepthMask(false);
            GL11.glClearDepth(.75);
            clear.invoke(null, GL11.GL_DEPTH_BUFFER_BIT);
            if (depth(1, 1).get(0) != .25f) throw new AssertionError("Masked depth clear or stale read");
            GL11.glDepthMask(true);
            GL11.glClearDepth(.375);
            clear.invoke(null, GL11.GL_DEPTH_BUFFER_BIT);
            GL11.glClearDepth(.625);
            clear.invoke(null, GL11.GL_DEPTH_BUFFER_BIT);
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(1, 1, 2, 2);
            GL11.glClearDepth(.875);
            clear.invoke(null, GL11.GL_DEPTH_BUFFER_BIT);
            FloatBuffer z = depth(4, 4);
            for (int y = 0; y < 4; ++y) for (int x = 0; x < 4; ++x) {
                float expected = x >= 1 && x <= 2 && y >= 1 && y <= 2 ? .875f : .625f;
                if (z.get(y * 4 + x) != expected) throw new AssertionError("Depth clear at " + x + "," + y);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        } finally {
            GL11.glPopAttrib();
        }
        System.out.println("NT_TEST depth clears and readback passed");
    }

    static FloatBuffer depth(int w, int h) {
        if (VULKAN) return read(w, h, GL11.GL_DEPTH_COMPONENT).asFloatBuffer();
        FloatBuffer out = BufferUtils.createFloatBuffer(w * h);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, out);
        return out;
    }
}
