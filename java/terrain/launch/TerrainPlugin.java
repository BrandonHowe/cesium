package terrain.launch;

import java.util.Map;
import net.minecraftforge.fml.relauncher.FMLLaunchHandler;
import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import net.minecraftforge.fml.relauncher.Side;

@IFMLLoadingPlugin.Name("Native Terrain")
@IFMLLoadingPlugin.MCVersion("1.8.9")
@IFMLLoadingPlugin.SortingIndex(1001) // after Forge has remapped the client to SRG names
@IFMLLoadingPlugin.TransformerExclusions("terrain.launch.")
public final class TerrainPlugin implements IFMLLoadingPlugin {
    @Override public String[] getASMTransformerClass() {
        return FMLLaunchHandler.side() == Side.SERVER || Boolean.getBoolean("nativeterrain.disable")
            ? new String[0] : new String[] {"terrain.launch.TerrainTransformer"};
    }

    @Override public String getModContainerClass() { return null; }
    @Override public String getSetupClass() { return null; }
    @Override public String getAccessTransformerClass() { return null; }
    @Override public void injectData(Map<String, Object> data) {}
}
