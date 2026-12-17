import java.util.Arrays;
import terrain.Section;

public final class SectionTest {
    private static void check(String name, byte[] section, int expected) {
        int actual = Section.exposedFaces(section);
        if (actual != expected) {
            throw new AssertionError(name + " expected " + expected + ", got " + actual);
        }
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) {
        byte[] cells = new byte[4096];
        check("empty", cells, 0);
        cells[0] = 1;
        check("single voxel", cells, 6);
        cells[1] = 1;
        check("shared face", cells, 10);
        cells[0] = cells[1] = 0;
        cells[15] = cells[16] = 1;
        check("no wrapping across rows", cells, 12);
        Arrays.fill(cells, (byte) 1);
        check("solid section", cells, 6 * 16 * 16);
        cells[273] = 0;
        check("interior cavity", cells, 6 * 16 * 16 + 6);
        try {
            Section.exposedFaces(new byte[1]);
            throw new AssertionError("Invalid section accepted");
        } catch (IllegalArgumentException expected) {
            System.out.println("PASS invalid size rejected");
        }
    }
}
