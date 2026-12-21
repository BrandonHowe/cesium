package terrain.launch;

import java.io.IOException;
import java.io.InputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

/** Check the installed renderer before modifying Minecraft classes. Never load Config during transformation. */
public final class OptiFineSupport {
    private static final String M5 = "OptiFine_1.8.9_HD_U_M5";
    private static final ClassLoader loader = OptiFineSupport.class.getClassLoader();

    private OptiFineSupport() {}

    public static boolean installed() {
        return loader.getResource("optifine/OptiFineClassTransformer.class") != null;
    }

    private static final class Version {
        static final boolean supported = detect();

        private static boolean detect() {
            try (InputStream in = loader.getResourceAsStream("Config.class")) {
                if (in == null) return false;
                ClassNode config = new ClassNode(Opcodes.ASM5);
                new ClassReader(in).accept(config, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                for (Object o : config.fields) {
                    FieldNode field = (FieldNode) o;
                    if ("VERSION".equals(field.name)) return M5.equals(field.value);
                }
            } catch (IOException | RuntimeException ignored) {
                // An unknown version must continue through OptiFine unchanged.
            }
            return false;
        }
    }

    /** On by default with Vulkan; -Dcesium.optifine=false keeps OptiFine on its own OpenGL path. */
    public static boolean requested() {
        return Boolean.getBoolean("cesium.vulkan") && !"false".equals(System.getProperty("cesium.optifine"));
    }

    static boolean compatible() {
        return requested() && Version.supported;
    }

    /** Called only at Forge init, after OptiFine has applied the player's options. */
    public static String check() {
        if (!requested()) return "OptiFine detected";
        if (!compatible()) return "OptiFine compatibility requires 1.8.9 HD U M5";
        try {
            Class<?> config = Class.forName("Config", true, loader);
            if (!M5.equals(config.getMethod("getVersion").invoke(null))) return "Unexpected OptiFine release";
            if ((Boolean) config.getMethod("isShaders").invoke(null)) return "OptiFine shader pack uses OpenGL";
            if ((Boolean) config.getMethod("isMultiTexture").invoke(null))
                return "OptiFine antialiasing or anisotropic filtering uses OpenGL";
            boolean ctm = (Boolean) config.getMethod("isConnectedTextures").invoke(null);
            System.out.println("[Cesium] OptiFine M5 compatibility, connected textures=" + ctm);
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return "Cannot verify OptiFine settings, keeping OpenGL. " + e;
        }
    }
}
