import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Compare RGB after presentation. The two processes have independent animation clocks. */
public final class CompareFrames {
    private static BufferedImage read(String root, String name) throws IOException {
        File file = new File(root, name + ".png");
        BufferedImage image = ImageIO.read(file);
        if (image == null) throw new IOException("Unreadable screenshot " + file);
        return image;
    }

    public static void main(String[] args) throws IOException {
        System.out.println("scene,frame,width,height,mean_absolute_rgb,exact_pixels,max_channel_over_8,max_channel_over_32");
        for (int i = 2; i < args.length; ++i) {
            String scene = args[i];
            for (int phase : new int[]{384, 480}) {
                String name = scene + "-" + phase;
                BufferedImage a = read(args[0], name);
                BufferedImage b = read(args[1], name);
                int w = a.getWidth(), h = a.getHeight();
                if (w != b.getWidth() || h != b.getHeight()) throw new IOException("Size mismatch " + name);
                int[] left = new int[w], right = new int[w];
                long total = 0, exact = 0, over8 = 0, over32 = 0;
                for (int y = 0; y < h; ++y) {
                    a.getRGB(0, y, w, 1, left, 0, w);
                    b.getRGB(0, y, w, 1, right, 0, w);
                    for (int x = 0; x < w; ++x) {
                        int peak = 0;
                        for (int shift = 0; shift < 24; shift += 8) {
                            int delta = Math.abs(((left[x] >> shift) & 255) - ((right[x] >> shift) & 255));
                            total += delta;
                            peak = Math.max(peak, delta);
                        }
                        if (peak == 0) ++exact;
                        if (peak > 8) ++over8;
                        if (peak > 32) ++over32;
                    }
                }
                System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%.6f,%d,%d,%d%n", scene, phase, w, h,
                        total / (3.0 * w * h), exact, over8, over32);
            }
        }
    }
}
