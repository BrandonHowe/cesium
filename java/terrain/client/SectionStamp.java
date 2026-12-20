package terrain.client;

/**
 * Installed only on the stock RenderChunk with a recognized frame-index method.
 * Each grid owns its stamp array. A section retains no world or grid reference.
 */
public interface SectionStamp {
    /** The stock rebuild flag reports every dirty write, including worker writes. */
    interface Updates {}
    void nt$attach(int[] stamps, int slot);
    int nt$slot();
}
