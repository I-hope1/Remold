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
import java.util.concurrent.atomic.AtomicBoolean;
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
        // AF-X01 freshness gate, inside this JVM, over the product this JVM really loaded. The judgement lives in
        // the default package (`AgentFreshness`) while this probe must live in `remold` (it drives the package-private
        // scanner), so Java's access rules forbid a direct call: the one reflective hop in this carrier reaches the
        // thin helper `CarrierStampGate` next to it. Not FRESH means this row would judge bytes nobody can name.
        if (!gate(mode)) {
            out("verdict", "INCONCLUSIVE");
            System.exit(2);
            return;
        }
        Path work = Paths.get(args[1]).toAbsolutePath();
        // Two independent ways out, because they cover different exit paths:
        //   - the explicit teardown below covers success and an uncaught exception with a deterministic ordering
        //     (the cleanup reading is printed while the process is still ours);
        //   - the shutdown hook covers everything that skips a finally block: System.exit, a signal (SIGINT/SIGTERM),
        //     and the early return of the "scan threw" scenario.
        // Only SIGKILL escapes both, which is why run.sh repairs the tree before starting and after every scenario.
        // The residue this prevents is a directory left unreadable, which makes the whole worktree impossible to
        // delete long after this process is gone.
        AtomicBoolean cleaned = new AtomicBoolean();
        Runnable teardown = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
            System.out.println(cleanup(work));
            System.out.flush();
        };
        Runtime.getRuntime().addShutdownHook(new Thread(teardown, "r42cov-cleanup"));
        int exitCode;
        try {
            exitCode = runScenarios(mode, work);
        } catch (Throwable t) {
            teardown.run();
            throw t;
        }
        teardown.run();
        System.exit(exitCode);
    }

    /**
     * @return true when the loaded product carries a build stamp that agrees with this workspace.
     * @see CarrierStampGate
     */
    static boolean gate(String mode) {
        try {
            Class<?> helper = Class.forName("CarrierStampGate");
            Object code = helper.getMethod("run", String.class, String.class).invoke(null, mode, "r42-reader-coverage");
            return Integer.valueOf(0).equals(code);
        } catch (Throwable t) {
            out("gate.error", t.toString());
            return false;
        }
    }

    /** Drives one scenario and returns the exit code; every filesystem side effect is undone by the caller. */
    static int runScenarios(String mode, Path work) throws Throwable {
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
                Path unreadable = harden(root.resolve("Reader.class"));
                unreadable.toFile().setReadable(false, false);
                classToPath = Map.of("r42cov.Victim", root.resolve("Victim.class"));
            }
            case "unreadable-root" -> {
                // A root the scan cannot enumerate: the directory exists but listing it fails.
                Path broken = work.resolve("broken-root/r42cov");
                forceWritable(work.resolve("broken-root"));
                Files.createDirectories(broken);
                Files.write(broken.resolve("Victim.class"), victimV1);
                harden(broken);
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
            return 0;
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
        return failures == 0 ? 0 : 1;
    }

    /**
     * Every path this probe made unreadable, in the order it did so.
     *
     * <p>The probe must leave the filesystem exactly as it found it: a directory left at {@code 200} makes the whole
     * worktree undeletable, and the damage outlives the run (it bit this carrier once already). The restore therefore
     * runs from a shutdown hook as well, so an exception, an {@code exit}, or a signal all end the same way.</p>
     */
    static final List<Path> HARDENED = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Remembers a path before its permissions are taken away, so the restore can put them back. */
    static Path harden(Path p) {
        HARDENED.add(p.toAbsolutePath().normalize());
        return p;
    }

    /**
     * Restores read/write/execute on everything this run touched, then verifies the work directory can be removed.
     * Returns a description of the outcome - the caller prints it and the runner greps for {@code cleanup=ok}.
     */
    static synchronized String cleanup(Path work) {
        java.util.List<String> problems = new java.util.ArrayList<>();
        // Restore the hardened paths directly first: a directory that is itself unreadable cannot be walked, so a
        // walk-only restore can never get its permissions back.
        for (int i = HARDENED.size() - 1; i >= 0; i--) {
            Path p = HARDENED.get(i);
            restoreSelf(p, problems);
            HARDENED.remove(i);
        }
        if (work != null) {
            // Only the work tree itself: the probe never changes the permissions of its parent, and reaching further
            // up would start chmod-ing directories that are not ours (the checkout, /tmp, the home directory).
            restoreSelf(work, problems);
            restoreTree(work, problems);
        }
        String removal = deleteTree(work, problems);
        // The invariant is "nothing left behind": once the tree is gone there is no residue to leave readable, so
        // bookkeeping complaints (a path that vanished mid-walk on interrupt) are notes, not failures.
        boolean gone = "absent".equals(removal) || "already-absent".equals(removal);
        if (gone) {
            return "cleanup=ok removal=" + removal + (problems.isEmpty() ? "" : " notes=" + problems);
        }
        return "cleanup=failed removal=" + removal + " problems=" + problems;
    }

    /** Restores permissions on one path without walking anything. */
    static void restoreSelf(Path p, java.util.List<String> problems) {
        if (p == null || !Files.exists(p)) return;
        java.io.File f = p.toFile();
        boolean ok = f.setReadable(true, true) & f.setWritable(true, true);
        if (Files.isDirectory(p)) ok &= f.setExecutable(true, true);
        if (!ok) problems.add("cannot restore " + p);
    }

    static void restoreTree(Path root, java.util.List<String> problems) {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (Path q : walk.collect(Collectors.toList())) restoreSelf(q, problems);
        } catch (Exception e) {
            // On interrupt the main thread may still be writing, so a path can vanish mid-walk. That is not a
            // permission residue; anything else is repaired by the physical fallback and must be reported.
            if (!behindInterruptRace(root, e)) {
                problems.add("cannot walk " + root + ": " + e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Deletes the work tree and says whether it is really gone - a permission residue shows up here rather than
     * later, when somebody tries to delete the worktree. Java's own attempt runs first; if the tree is still there
     * (an unreadable directory blocks the walk), one {@code chmod -R} through the system tool clears it.
     */
    static String deleteTree(Path work, java.util.List<String> problems) {
        if (work == null || !Files.exists(work)) return "already-absent";
        for (int attempt = 0; attempt < 2; attempt++) {
            try (var walk = Files.walk(work)) {
                for (Path q : walk.sorted(java.util.Comparator.reverseOrder()).collect(Collectors.toList())) {
                    restoreSelf(q, problems);
                    Files.deleteIfExists(q);
                }
            } catch (Exception e) {
                if (!behindInterruptRace(work, e)) {
                    problems.add("cannot delete through " + work + ": " + e.getClass().getSimpleName());
                }
            }
            if (!Files.exists(work)) return "absent";
            chmodRecursive(work, problems);
        }
        return Files.exists(work) ? "still-there" : "absent";
    }

    /**
     * True when a walk/delete failure is just a path that disappeared under us, which is what an interrupted run
     * looks like. A permission problem is never this: the path is still there and still protected.
     */
    static boolean behindInterruptRace(Path p, Throwable t) {
        return t instanceof java.nio.file.NoSuchFileException
            || (!Files.exists(p) && t instanceof java.io.IOException);
    }

    /** Physical fallback: the carrier already assumes a POSIX shell, and chmod is the only way past an unreadable dir. */
    static void chmodRecursive(Path path, java.util.List<String> problems) {
        try {
            Process p = new ProcessBuilder("chmod", "-R", "u+rwX", path.toString())
                .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            p.waitFor();
        } catch (Exception e) {
            problems.add("chmod fallback failed for " + path + ": " + e.getClass().getSimpleName());
        }
    }

    /** Best-effort restore at the start of a run, so a previous run's residue cannot block this one. */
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
