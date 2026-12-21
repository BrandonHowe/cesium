package terrain.launch;

import java.util.Map;
import net.minecraftforge.fml.relauncher.FMLLaunchHandler;
import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import net.minecraftforge.fml.relauncher.Side;

@IFMLLoadingPlugin.Name("Cesium")
@IFMLLoadingPlugin.MCVersion("1.8.9")
@IFMLLoadingPlugin.SortingIndex(1001) // after Forge has remapped the client to SRG names
@IFMLLoadingPlugin.TransformerExclusions("terrain.launch.")
public final class TerrainPlugin implements IFMLLoadingPlugin {
    static { defaults(); }

    /**
     * Zero-config defaults, applied before any class is transformed. The
     * Vulkan renderer turns on when this jar carries a Vulkan backend for
     * the current platform. An explicit -Dcesium.vulkan value always wins,
     * and a failed Vulkan start still falls back to OpenGL. OptiFine M5
     * compatibility defaults on in {@link OptiFineSupport#requested()}.
     */
    static void defaults() {
        if (System.getProperty("cesium.vulkan") == null && vulkanBundled())
            System.setProperty("cesium.vulkan", "true");
    }

    private static boolean vulkanBundled() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "");
        if (!("amd64".equals(arch) || "x86_64".equals(arch))) return false;
        String library = os.startsWith("linux") ? "/natives/linux-x86_64/libcesiumvk.so"
                : os.startsWith("windows") ? "/natives/windows-x86_64/cesiumvk.dll" : null;
        return library != null && TerrainPlugin.class.getResource(library) != null;
    }

    @Override public String[] getASMTransformerClass() {
        return FMLLaunchHandler.side() == Side.SERVER || Boolean.getBoolean("cesium.disable")
            ? new String[0] : new String[] {"terrain.launch.TerrainTransformer"};
    }

    @Override public String getModContainerClass() { return null; }
    @Override public String getSetupClass() { return null; }
    @Override public String getAccessTransformerClass() { return null; }
    @Override public void injectData(Map<String, Object> data) {}
}
