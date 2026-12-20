package terrain.client;

import java.util.Set;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.EnumFacing;

/** Implemented by the game's own visibility record via the Forge transformer. */
public interface SectionInfo extends SectionEntry {
    Set<EnumFacing> nt$path();
    SectionInfo nt$next(RenderChunk section, EnumFacing incoming, int depth);
}
