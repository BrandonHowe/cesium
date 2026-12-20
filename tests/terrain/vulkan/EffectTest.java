package terrain.vulkan;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Compile the interface of every effect from the local, unmodified game jar. */
public final class EffectTest {
    private static final String PREFIX = "assets/minecraft/shaders/program/";

    private static String source(ZipFile file, String name) throws Exception {
        try (InputStream in = file.getInputStream(file.getEntry(PREFIX + name))) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] block = new byte[4096];
            int got;
            while ((got = in.read(block)) > 0) data.write(block, 0, got);
            return data.toString("UTF-8");
        }
    }

    public static void main(String[] args) throws Exception {
        ProcessBuilder command = new ProcessBuilder(args[1], "--quiet", "--stdin", "-V", "-S", "vert",
                "-o", new File(args[2], "check.spv").getAbsolutePath());
        command.redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.INHERIT);
        int count = 0, failed = 0;
        try (ZipFile file = new ZipFile(args[0])) {
            Enumeration<? extends ZipEntry> files = file.entries();
            while (files.hasMoreElements()) {
                String name = files.nextElement().getName();
                if (!name.startsWith(PREFIX) || !name.endsWith(".json")) continue;
                String program = name.substring(PREFIX.length());
                String object = source(file, program);
                PostEffects effect = new PostEffects();
                for (boolean vertex : new boolean[]{true, false}) {
                    String field = vertex ? "vertex" : "fragment";
                    Matcher m = Pattern.compile("\"" + field + "\"\\s*:\\s*\"(\\w+)\"").matcher(object);
                    if (!m.find()) throw new AssertionError("Missing " + field + " in " + program);
                    String stage = m.group(1) + (vertex ? ".vsh" : ".fsh");
                    String translated = effect.translate(source(file, stage), vertex);
                    command.command().set(5, vertex ? "vert" : "frag");
                    Process process = command.start();
                    try (OutputStream stream = process.getOutputStream()) {
                        stream.write(translated.getBytes(StandardCharsets.UTF_8));
                    }
                    if (process.waitFor() != 0) {
                        System.err.println("Translation failed for " + program + " " + stage);
                        failed++;
                    }
                }
                count++;
            }
        }
        if (count < 20 || failed > 0) throw new AssertionError("Compiled " + count + " programs, errors " + failed);
        System.out.println("PASS " + count + " post-processing shader programs");
    }
}
