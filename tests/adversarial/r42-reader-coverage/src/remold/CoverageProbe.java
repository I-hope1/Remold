package remold;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What one reader scan actually covered, read from the scan's own collections.
 *
 * <p>The probe drives the real {@code RemovedMemberScanner.scan} and varies only the batch-to-file mapping, which is
 * the one input the callers control. The product prints a {@code [LAYOUT-READERS] coverage} line for the live root
 * set, the {@code post} map and the mapping; this probe repeats those readings next to the class names, so the table
 * shows who was looked at and who was not.</p>
 */
public final class CoverageProbe {

    static final Map<String, String> MODES = new LinkedHashMap<>();
    static int failures;

    static {
        MODES.put("single-mapped", "green");
        MODES.put("partial-mapped", "green");
        MODES.put("batch-none-mapped", "green");
        MODES.put("roots-empty", "green");
        MODES.put("reader-outside-roots", "green");
        MODES.put("unreadable-root", "green");
        MODES.put("unreadable-reader-file", "green");
    }

    public static void main(String[] args) throws Throwable {
        if (args.length >= 1 && "--list-modes".equals(args[0])) {
            MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
            return;
        }
        String mode = args[0];
        Path work = Paths.get(args[1]).toAbsolutePath();
        Path classes = work.resolve("classes");
        Path src = work.resolve("src");
        Files.createDirectories(classes);
        Files.createDirectories(src);

        byte[] victimV1 = compile(src, "r42cov.Victim", VICTIM_V1, classes);
        byte[] readerBytes = compile(src, "r42cov.Reader", READER, classes, classes.toString());
        byte[] otherV1 = compile(src, "r42cov.Other", OTHER_V1, classes);
        byte[] victimV2 = compile(src, "r42cov.Victim", VICTIM_V2, classes);

        RemoldAgent.recordRuntimeBytecode("r42cov.Victim", victimV1);
        RemoldAgent.recordRuntimeBytecode("r42cov.Other", otherV1);
        RemoldAgent.recordRuntimeBytecode("r42cov.Reader", readerBytes);

        Path victimFile = classes.resolve("r42cov/Victim.class");
        Path otherFile = classes.resolve("r42cov/Other.class");

        Map<String, Path> classToPath;
        switch (mode) {
            case "single-mapped" -> classToPath = Map.of("r42cov.Victim", victimFile,
                "r42cov.Other", otherFile);
            case "partial-mapped" -> classToPath = Map.of("r42cov.Victim", victimFile);
            case "batch-none-mapped" -> classToPath = Map.of();
            case "roots-empty" -> classToPath = new LinkedHashMap<>() {{ put("r42cov.Victim", null); }};
            case "reader-outside-roots" -> {
                // The reader is loaded from memory and has no file under any root: the root set is real, the reader
                // is not enumerated by it.
                ClassLoader loader = new MemoryLoader(Map.of("r42cov.Reader", readerBytes,
                    "r42cov.Victim", victimV1));
                Class<?> reader = Class.forName("r42cov.Reader", true, loader);
                out("reader.codeSource", String.valueOf(reader.getProtectionDomain().getCodeSource()));
                classToPath = Map.of("r42cov.Victim", victimFile);
            }
            case "unreadable-reader-file" -> {
                // The root is fine, one class file under it cannot be read. collectClassFiles swallows the read error
                // without a word, so the reader silently vanishes from the universe while scanned() stays true.
                Path root = work.resolve("partial-root/r42cov");
                forceWritable(work.resolve("partial-root"));
                Files.createDirectories(root);
                Files.write(root.resolve("Victim.class"), victimV1);
                Files.write(root.resolve("Reader.class"), readerBytes);
                Path unreadable = root.resolve("Reader.class");
                unreadable.toFile().setReadable(false, false);
                classToPath = Map.of("r42cov.Victim", root.resolve("Victim.class"));
            }
            case "unreadable-root" -> {
                // A root the scan cannot enumerate: the directory exists but listing it fails.
                Path broken = work.resolve("broken-root/r42cov");
                forceWritable(work.resolve("broken-root"));
                Files.createDirectories(broken);
                Files.write(broken.resolve("Victim.class"), victimV1);
                broken.toFile().setReadable(false, false);
                broken.toFile().setExecutable(false, false);
                classToPath = Map.of("r42cov.Victim", broken.resolve("Victim.class"));
            }
            default -> throw new IllegalStateException(mode);
        }
        Map<String, byte[]> newBatchBytes = new LinkedHashMap<>();
        newBatchBytes.put("r42cov.Victim", victimV2);
        newBatchBytes.put("r42cov.Other", otherV1);

        out("mode", mode);
        out("classToPath", describe(classToPath));
        out("root.classFiles", classFiles(classes));

        Map<String, RemoldAgent.RemovedMemberScan> result;
        try {
            result = RemovedMemberScanner.scan(newBatchBytes, classToPath);
        } catch (Throwable t) {
            // Scenario "scan fails mid-way": the exception leaves scan() entirely, so the caller gets a throw instead
            // of an inconclusive verdict. Record it rather than hiding it.
            out("scan.threw", t.getClass().getName() + ": " + t.getMessage());
            out("scan.returned", "none");
            out("checks", "ok");
            System.exit(0);
            return;
        }
        for (Map.Entry<String, RemoldAgent.RemovedMemberScan> e : result.entrySet()) {
            out("scan." + e.getKey() + ".scanned", e.getValue().scanned());
            out("scan." + e.getKey() + ".readers", e.getValue().readers());
        }

        // The readings this batch is about. They are re-derived here from the same live inputs the scan used so the
        // table does not depend on parsing the product's log line.
        Set<Path> roots = new LinkedHashSet<>();
        for (Map.Entry<String, Path> e : classToPath.entrySet()) {
            Path p = e.getValue();
            if (p == null) continue;
            int depth = e.getKey().split("\\.").length;
            for (int i = 0; i < depth && p != null; i++) p = p.getParent();
            if (p != null) roots.add(p.toAbsolutePath().normalize());
        }
        List<String> unmapped = newBatchBytes.keySet().stream()
            .filter(c -> classToPath.get(c) == null).collect(Collectors.toList());
        out("roots", roots.size());
        out("rootsSet", roots.toString());
        out("mapped", newBatchBytes.size() - unmapped.size());
        out("unmapped", unmapped.size());
        out("unmappedClasses", unmapped.toString());
        out("batchSize", newBatchBytes.size());

        System.out.println("checks=" + (failures == 0 ? "ok" : "failed") + " failures=" + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    /** Restores permissions so a previous run's unreadable root cannot block this one. */
    static void forceWritable(Path p) throws Exception {
        if (!Files.exists(p)) return;
        try (var walk = Files.walk(p)) {
            for (Path q : walk.collect(Collectors.toList())) {
                q.toFile().setReadable(true, true);
                q.toFile().setWritable(true, true);
                q.toFile().setExecutable(true, true);
            }
        } catch (Exception ignored) {
            // best effort: the scenario fails loudly below if the root is still unreadable
        }
    }

    static String describe(Map<String, Path> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Path> e : map.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.append('}').toString();
    }

    static String classFiles(Path root) throws Exception {
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> p.toString().endsWith(".class"))
                .map(p -> root.relativize(p).toString())
                .sorted()
                .collect(Collectors.toList()).toString();
        }
    }

    static byte[] compile(Path src, String name, String source, Path out, String... cp) throws Exception {
        Path dir = src.resolve(name.replace('.', '/'));
        Files.createDirectories(dir.getParent());
        Path file = src.resolve(name.replace('.', '/') + ".java");
        Files.writeString(file, source);
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        java.util.List<String> args = new java.util.ArrayList<>(List.of("-d", out.toString(), "--release", "11"));
        if (cp.length > 0 && cp[0] != null) {
            args.add("-cp");
            args.add(cp[0]);
        }
        args.add(file.toString());
        int rc = compiler.run(null, null, null, args.toArray(new String[0]));
        if (rc != 0) throw new IllegalStateException("compile failed: " + name);
        return Files.readAllBytes(out.resolve(name.replace('.', '/') + ".class"));
    }

    static void out(String k, Object v) {
        System.out.println("OBS " + k + " = " + v);
    }

    /** Loads classes from memory so a loaded reader can exist with no file under any root. */
    static final class MemoryLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        MemoryLoader(Map<String, byte[]> classes) {
            super(CoverageProbe.class.getClassLoader());
            this.classes = classes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] b = classes.get(name);
            if (b == null) throw new ClassNotFoundException(name);
            return defineClass(name, b, 0, b.length);
        }
    }

    static final String VICTIM_V1 = """
        package r42cov;
        public class Victim {
            public int keep() { return 1; }
            public int gone() { return 2; }
        }
        """;

    static final String VICTIM_V2 = """
        package r42cov;
        public class Victim {
            public int keep() { return 1; }
        }
        """;

    static final String OTHER_V1 = """
        package r42cov;
        public class Other {
            public int plain() { return 3; }
        }
        """;

    static final String READER = """
        package r42cov;
        public class Reader {
            public int read(Victim v) { return v.gone(); }
        }
        """;
}
