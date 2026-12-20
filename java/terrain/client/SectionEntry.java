package terrain.client;

import net.minecraft.client.renderer.chunk.RenderChunk;

/** Common read-only part of the Forge and M5 visibility records. */
public interface SectionEntry {
    RenderChunk nt$section();
}
