package remold;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.tools.ToolProvider;

/**
 * R42: why does {@code [LAYOUT-READERS]} report {@code dangling=0} while a real {@code invokevirtual} reader dies with
 * {@code NoSuchMethodError} after the redefine?
 *
 * <p>This probe drives the <b>real</b> {@code RemovedMemberScanner.scan} - no reimplementation of the judgement - and
 * varies only the two inputs the caller controls: whether the reader's class file is reachable from the project roots,
 * and whether the reader is loaded from those roots. That isolates "the scan never looked at the reader" from "the scan
 * looked and failed to match it".</p>
 */
public final class R42Probe {

    static final Map<String, String> MODES = new LinkedHashMap<>();
    static String MODE = "r42";
    static int checks;
    static int failures;

    static {
        MODES.put("roots-empty", "green");
        MODES.put("roots-with-reader", "green");
        MODES.put("reader-outside-roots", "green");
        MODES.put("desc-mismatch", "green");
    }

    public static void main(String[] args) throws Throwable {
        if (args.length >= 1 && "--list-modes".equals(args[0])) {
            MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
            return;
        }
        MODE = args[0];
        Path work = Paths.get(args[1]).toAbsolutePath();
        if (!MODES.containsKey(MODE)) {
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        Path classes = work.resolve("classes");
        Path src = work.resolve("src");
        Files.createDirectories(classes);
        Files.createDirectories(src);
        // Order matters and mirrors reality: the reader is compiled against the *old* API, then the victim loses the
        // method. Compiling v2 first would leave no such method for the reader to call.
        byte[] victimV1 = compile(work, "r42.Victim", VICTIM_V1, classes, null);
        String readerSource = "desc-mismatch".equals(MODE) ? READER_WRONG_DESC : READER;
        byte[] readerBytes = compile(work, "r42.Reader", readerSource, classes, classes.toString());
        byte[] victimV2 = compile(work, "r42.Victim", VICTIM_V2, classes, null);

        // The runtime baseline the product keeps for an already-loaded class.
        RemoldAgent.recordRuntimeBytecode("r42.Victim", victimV1);
        RemoldAgent.recordRuntimeBytecode("r42.Reader", readerBytes);

        ClassLoader readerLoader;
        if ("reader-outside-roots".equals(MODE)) {
            readerLoader = new MemoryLoader(Map.of("r42.Reader", readerBytes, "r42.Victim", victimV1));
        } else {
            readerLoader = new URLClassLoader(new URL[] { classes.toUri().toURL() },
                R42Probe.class.getClassLoader());
        }
        Class<?> reader = Class.forName("r42.Reader", true, readerLoader);
        out("reader.codeSource", codeSourceOf(reader));

        Map<String, Path> classToPath;
        if ("roots-empty".equals(MODE)) {
            classToPath = Map.of();
        } else {
            classToPath = Map.of("r42.Victim", classes.resolve("r42/Victim.class"));
        }
        out("classToPath", classToPath.isEmpty() ? "<empty>" : classToPath.values().toString());
        out("classFilesUnderRoots", classFiles(classes).toString());

        Map<String, RemoldAgent.RemovedMemberScan> scan =
            RemovedMemberScanner.scan(Map.of("r42.Victim", victimV2), classToPath);
        out("scan.entries", scan.size());
        List<String> readers = new ArrayList<>();
        for (Map.Entry<String, RemoldAgent.RemovedMemberScan> e : scan.entrySet()) {
            RemoldAgent.RemovedMemberScan s = e.getValue();
            out("scan." + e.getKey() + ".scanned", s.scanned());
            out("scan." + e.getKey() + ".readers", s.readers());
            readers.addAll(s.readers());
        }
        out("scan.readersTotal", readers.size());
        check(scan.containsKey("r42.Victim"), "the scanner produced a verdict for the batch class with a removed method");
        switch (MODE) {
            case "roots-empty" -> {
                // Measured: the flag stays true - the scan believes it produced a definitive verdict even though its
                // universe held only the batch class. The fail-open is at the universe level, not at the flag.
                check(scan.get("r42.Victim").scanned(),
                    "with no project roots the scan still reports scanned=true (a definitive verdict on a 1-class universe)");
                check(readers.isEmpty(), "and the reader is reported as absent: dangling=0 (readers=" + readers + ")");
            }
            case "roots-with-reader" -> {
                check(scan.get("r42.Victim").scanned(), "with the project root supplied the scan really runs");
                check(readers.contains("r42.Reader"), "the invokevirtual reader on disk under the root IS found (readers=" + readers + ")");
            }
            case "reader-outside-roots" -> {
                check(readers.isEmpty(),
                    "a reader loaded from outside the project roots is invisible even though it is loaded (readers="
                        + readers + ")");
            }
            case "desc-mismatch" -> {
                check(readers.isEmpty(),
                    "a reader calling a different descriptor is not counted (desc-sensitive, readers=" + readers + ")");
            }
            default -> throw new IllegalStateException(MODE);
        }
        out("checks", checks);
        out("failures", failures);
        String verdict = failures == 0 ? "GREEN" : "RED";
        out("VERDICT", verdict);
        boolean matches = (failures == 0) == "green".equals(MODES.get(MODE));
        out("verdictMatchesDeclaration", matches);
        System.exit(matches ? 0 : 1);
    }

    static final String VICTIM_V1 = """
        package r42;
        public class Victim {
            public int keep() { return 1; }
            public int gone() { return 2; }
        }
        """;

    static final String VICTIM_V2 = """
        package r42;
        public class Victim {
            public int keep() { return 1; }
        }
        """;

    static final String READER = """
        package r42;
        public class Reader {
            public int call(Victim victim) { return victim.gone(); }
        }
        """;

    /** Same shape, but the call site names a descriptor the removed method never had. */
    static final String READER_WRONG_DESC = """
        package r42;
        public class Reader {
            public long call(Victim victim) { return victim.keep(); }
        }
        """;

    static String codeSourceOf(Class<?> type) {
        try {
            java.security.CodeSource cs = type.getProtectionDomain().getCodeSource();
            return cs == null || cs.getLocation() == null ? "<none>" : cs.getLocation().toString();
        } catch (Throwable t) {
            return "<error: " + t + ">";
        }
    }

    static List<String> classFiles(Path root) {
        try (var walk = Files.walk(root)) {
            return walk.filter(p -> p.toString().endsWith(".class"))
                .map(p -> root.relativize(p).toString())
                .sorted()
                .collect(Collectors.toList());
        } catch (IOException e) {
            return List.of("<unreadable: " + e + ">");
        }
    }

    static byte[] compile(Path work, String dotName, String source, Path out, String classpath) throws IOException {
        Path file = work.resolve("src/" + dotName.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("no system javac");
        List<String> options = new ArrayList<>(List.of("-proc:none", "-nowarn", "-d", out.toString()));
        if (classpath != null) {
            options.add("-classpath");
            options.add(classpath);
        }
        boolean ok = Boolean.TRUE.equals(compiler.getTask(null, null, null, options, null,
            compiler.getStandardFileManager(null, null, null).getJavaFileObjectsFromFiles(List.of(file.toFile())))
            .call());
        if (!ok) throw new IllegalStateException("javac rejected " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    static final class MemoryLoader extends ClassLoader {
        private final Map<String, byte[]> classes;

        MemoryLoader(Map<String, byte[]> classes) {
            super(R42Probe.class.getClassLoader());
            this.classes = new LinkedHashMap<>(classes);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) throw new ClassNotFoundException(name);
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    static void check(boolean ok, String message) {
        checks++;
        if (!ok) failures++;
        out("check." + checks, (ok ? "PASS: " : "FAIL: ") + message);
    }

    static void out(String key, Object value) {
        System.out.println("OBS " + MODE + "." + key + " = " + value);
    }
}
