import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * AF-X01: does the freshness gate judge the product the JVM actually loaded, and does it judge it by the
 * stamp the build wrote into that product?
 *
 * <p>Two readings per row, kept apart on purpose:</p>
 * <ul>
 *   <li>{@code stamp} — the judgement under test (product bytes / build output / source fingerprint);</li>
 *   <li>{@code canonical} — the previous scheme's relocation-normalised text comparison, now diagnostic
 *       only. It cannot see method bodies, so "stamp STALE + canonical FRESH" is the evidence that the
 *       red is produced by the stamp and not by a weaker gate that rejected first.</li>
 * </ul>
 *
 * <p>The load-bearing row is {@code relocated-jar}: a normally relocated release jar MUST be judged fresh,
 * otherwise the whole scheme is a false red and every probe running with {@code -javaagent} would fail for
 * the wrong reason. The distortion rows must be judged stale, "cannot tell" is a separate verdict that
 * never counts as a pass, and {@code stale-stamp} is the reverse control that pins the attribution.</p>
 */
public final class AgentFreshnessProbe {

    static final Map<String, String> MODES = new LinkedHashMap<>();
    static int checks;
    static int failures;
    static Path work;
    /** Primary readings of this row, echoed as flat OBS keys so the carrier table can show them side by side. */
    static String primaryStamp;
    static String primaryReason;
    static String primaryCanonical;

    static {
        MODES.put("relocated-jar", "green");
        MODES.put("source-newer-than-jar", "green");
        MODES.put("jar-rebuilt-stale-content", "green");
        MODES.put("jar-replaced", "green");
        MODES.put("wrong-product-loaded", "green");
        MODES.put("unknown-product", "green");
        MODES.put("stale-stamp", "green");
        MODES.put("raw-byte-control", "green");
    }

    public static void main(String[] args) throws Throwable {
        if (args.length >= 1 && "--list-modes".equals(args[0])) {
            MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
            return;
        }
        // Process-level helpers used by reverse-control.sh: judge one product in a fresh JVM, and craft a
        // jar whose method body was rewritten while its stamp was left alone.
        if (args.length >= 2 && "--inspect".equals(args[0])) {
            MODE = "inspect";
            Path product = Paths.get(args[1]);
            Path root = args.length >= 3 ? Paths.get(args[2]) : AgentFreshness.detectWorkspaceRoot();
            AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(product, root);
            report("inspect", stamped);
            String canonical = String.valueOf(AgentFreshness.canonicalVerdict(product, root));
            out("canonical", canonical);
            out("stamp", String.valueOf(stamped.verdict));
            out("reason", stamped.reason);
            out("VERDICT", stamped.verdict == AgentFreshness.Verdict.FRESH ? "FRESH"
                : stamped.verdict == AgentFreshness.Verdict.STALE ? "STALE" : "INCONCLUSIVE");
            System.exit(stamped.verdict == AgentFreshness.Verdict.FRESH ? 0
                : stamped.verdict == AgentFreshness.Verdict.STALE ? 1 : 2);
        }
        if (args.length >= 3 && "--craft-body-edit".equals(args[0])) {
            MODE = "craft";
            Path source = Paths.get(args[1]);
            Path target = Paths.get(args[2]);
            byte[] fixed = entry(source, "remold/ref/InitFix.class");
            Map<String, byte[]> replacements = new LinkedHashMap<>();
            replacements.put("remold/ref/InitFix.class", withNopInMethodBody(fixed));
            rewriteJar(source, target, replacements);
            out("crafted", target);
            out("bodyEdited.raw", sha(withNopInMethodBody(fixed)));
            out("original.raw", sha(fixed));
            out("canonicalUnchanged", AgentFreshness.canonicalDigest(withNopInMethodBody(fixed))
                .equals(AgentFreshness.canonicalDigest(fixed)));
            return;
        }
        String mode = args[0];
        MODE = mode;
        Path root = Paths.get(args[1]);
        if (!MODES.containsKey(mode)) {
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        Path jar = root.resolve("core/build/libs/remold-agent.jar");
        Path built = root.resolve("core/build/classes/java/main/remold/ref/InitFix.class");
        if (!Files.isRegularFile(jar) || !Files.isRegularFile(built)) {
            out("failure", "jar or build output missing");
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        String jarStamp = stampText(jar);
        if (jarStamp == null) {
            // The whole carrier is about the product carrying its provenance; without it nothing can be read.
            out("failure", "the release jar carries no " + AgentFreshness.STAMP_ENTRY);
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        byte[] jarBytes = entry(jar, "remold/ref/InitFix.class");
        byte[] builtBytes = Files.readAllBytes(built);
        work = Files.createTempDirectory("af-x01-");
        try {
            switch (mode) {
                case "relocated-jar" -> relocatedJar(root, jar);
                case "raw-byte-control" -> rawByteControl(root, jar, jarBytes, builtBytes);
                case "source-newer-than-jar" -> sourceNewerThanJar(root, jar, jarStamp);
                case "jar-rebuilt-stale-content" -> jarRebuiltStaleContent(root, jar, jarStamp, builtBytes);
                case "jar-replaced" -> jarReplaced(root, jar, jarStamp);
                case "wrong-product-loaded" -> wrongProductLoaded(root, jar);
                case "unknown-product" -> unknownProduct(root, jar);
                case "stale-stamp" -> staleStamp(root, jar, jarStamp);
                default -> throw new IllegalStateException(mode);
            }
        } finally {
            deleteTree(work);
        }
        out("stamp", primaryStamp == null ? "-" : primaryStamp);
        out("reason", primaryReason == null ? "-" : primaryReason);
        out("canonical", primaryCanonical == null ? "-" : primaryCanonical);
        out("checks", checks);
        out("failures", failures);
        String verdict = failures == 0 ? "GREEN" : "RED";
        out("VERDICT", verdict);
        boolean matches = (failures == 0) == "green".equals(MODES.get(mode));
        out("verdictMatchesDeclaration", matches);
        System.exit(matches ? 0 : 1);
    }

    // ------------------------------------------------------------------------------------------
    // Rows
    // ------------------------------------------------------------------------------------------

    /** The normal case that must be green: the relocated release jar judges itself fresh. */
    static void relocatedJar(Path root, Path jar) {
        AgentFreshness.Located located = AgentFreshness.locateProduct();
        out("stamp.verdict", "n/a");
        out("loaded.via", located.via);
        check(located.product != null, "the probe can name the product the JVM actually loaded (locator="
            + located.via + ")");
        AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(located.product, root);
        report("loaded", stamped);
        check(stamped.verdict == AgentFreshness.Verdict.FRESH,
            "a normally relocated release jar is judged FRESH by the build stamp inside it (reason="
                + stamped.reason + ")");
        check("jar".equals(stamped.readings.get("product.form")),
            "the product read is a jar, not a classes directory (form=" + stamped.readings.get("product.form") + ")");
        AgentFreshness.Verdict canonical = canonical(located.product, root);
        check(canonical == AgentFreshness.Verdict.FRESH,
            "and the canonical diagnostic agrees with it on the undisturbed product");
        // The other loadable product form: an unpacked classes directory (what a Gradle probe classpath
        // resolves to). It carries the form=dir stamp written next to the classes.
        AgentFreshness.StampVerdict directory = AgentFreshness.inspect(
            root.resolve("core/build/classes/java/main"), root);
        report("directory", directory);
        check(directory.verdict == AgentFreshness.Verdict.FRESH,
            "the classes directory this build produced also identifies itself via its form=dir stamp (reason="
                + directory.reason + ")");
        out("loadedProduct", String.valueOf(located.product));
    }

    /** Control: raw bytes really do differ, so a raw comparison would be a false red. */
    static void rawByteControl(Path root, Path jar, byte[] jarBytes, byte[] builtBytes) throws Exception {
        String rawJar = sha(jarBytes);
        String rawBuilt = sha(builtBytes);
        out("jar.raw", rawJar);
        out("build.raw", rawBuilt);
        check(!rawJar.equals(rawBuilt),
            "control: raw bytes really do differ, so a raw comparison would be a false red");
        check(AgentFreshness.judge(jarBytes, builtBytes) == AgentFreshness.Verdict.FRESH,
            "and the canonical judgement is not fooled by that difference");
        canonical(jar, root);
        AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(jar, root);
        report("control", stamped);
        check(stamped.verdict == AgentFreshness.Verdict.FRESH,
            "while the stamp judgement agrees: relocation is not a content change");
    }

    /**
     * Sources moved on after the jar was built. Modelled by a self-consistent jar whose stamp records an
     * older source fingerprint: the product bytes still match the stamp, so only the sources axis may fire.
     */
    static void sourceNewerThanJar(Path root, Path jar, String jarStamp) throws Exception {
        String olderFingerprint = shaFull(("pre-edit source tree|" + jarStamp).getBytes("UTF-8"));
        String older = setField(setField(jarStamp, "stamp.git.sha", "0000000000000000000000000000000000000000"),
            "stamp.sources.fingerprint", olderFingerprint);
        Path product = rewriteJar(jar, work.resolve("newer-source.jar"), Map.of(AgentFreshness.STAMP_ENTRY,
            older.getBytes("UTF-8")));
        AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(product, root);
        report("stale", stamped);
        check(stamped.verdict == AgentFreshness.Verdict.STALE,
            "a jar built before the sources moved on is judged STALE");
        check("sources".equals(stamped.reason),
            "and only the sources axis fires (reason=" + stamped.reason + "), so the product still matches its own stamp");
        AgentFreshness.Verdict canonical = canonical(product, root);
        check(canonical == AgentFreshness.Verdict.FRESH,
            "the canonical diagnostic alone cannot see this (it compares products, never sources): " + canonical);
    }

    /**
     * The jar was rebuilt, but from a stale classes directory. Modelled by a jar whose stamp records
     * pre-relocation hashes that differ from the current build output; the jar's own bytes still match the
     * stamp, so the build-output axis is the only one that may fire.
     */
    static void jarRebuiltStaleContent(Path root, Path jar, String jarStamp, byte[] builtBytes) throws Exception {
        String stalePre = shaFull(withExtraField(builtBytes, "leftOverFromAnEarlierBuild"));
        String text = setField(jarStamp, "stamp.class.remold/ref/InitFix.class.pre", stalePre);
        Path product = rewriteJar(jar, work.resolve("rebuild-stale.jar"), Map.of(AgentFreshness.STAMP_ENTRY,
            text.getBytes("UTF-8")));
        AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(product, root);
        report("stale", stamped);
        check(stamped.verdict == AgentFreshness.Verdict.STALE,
            "a jar rebuilt from a stale classes directory is judged STALE");
        check("build-output".equals(stamped.reason),
            "and only the build-output axis fires (reason=" + stamped.reason + ")");
        AgentFreshness.Verdict canonical = canonical(product, root);
        check(canonical == AgentFreshness.Verdict.FRESH,
            "the canonical diagnostic alone cannot see this either: " + canonical);
    }

    /**
     * The whole product was replaced by another build: different class content, a stamp that is consistent
     * with that content, and different provenance. Both the build-output and sources axes must fire.
     */
    static void jarReplaced(Path root, Path jar, String jarStamp) throws Exception {
        byte[] remoteAgent = entry(jar, "remold/RemoldAgent.class");
        byte[] remoteFix = entry(jar, "remold/ref/InitFix.class");
        byte[] replacedAgent = withExtraField(remoteAgent, "smuggledIntoTheRelease");
        byte[] replacedFix = withExtraField(remoteFix, "smuggledIntoTheRelease");
        String text = setField(jarStamp, "stamp.git.sha", "1111111111111111111111111111111111111111");
        text = setField(text, "stamp.sources.fingerprint",
            shaFull("a different checkout entirely".getBytes("UTF-8")));
        text = setField(text, "stamp.class.remold/RemoldAgent.class.post", shaFull(replacedAgent));
        text = setField(text, "stamp.class.remold/RemoldAgent.class.pre", shaFull(replacedAgent));
        text = setField(text, "stamp.class.remold/ref/InitFix.class.post", shaFull(replacedFix));
        text = setField(text, "stamp.class.remold/ref/InitFix.class.pre", shaFull(replacedFix));
        Map<String, byte[]> replacements = new LinkedHashMap<>();
        replacements.put("remold/RemoldAgent.class", replacedAgent);
        replacements.put("remold/ref/InitFix.class", replacedFix);
        replacements.put(AgentFreshness.STAMP_ENTRY, text.getBytes("UTF-8"));
        Path product = rewriteJar(jar, work.resolve("replaced.jar"), replacements);
        AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(product, root);
        report("stale", stamped);
        check(stamped.verdict == AgentFreshness.Verdict.STALE,
            "a jar replaced by another build is judged STALE");
        check(stamped.reason.contains("build-output") && stamped.reason.contains("sources"),
            "with both the build-output and the sources axes firing (reason=" + stamped.reason + ")");
        AgentFreshness.Verdict canonical = canonical(product, root);
        check(canonical == AgentFreshness.Verdict.STALE,
            "an API-level replacement is visible to the canonical diagnostic too: " + canonical);
    }

    /**
     * The JVM loaded a different product than this workspace built. Proven through the code source of a class
     * actually loaded from that product by a child class loader, not through a path assembled by the probe.
     */
    static void wrongProductLoaded(Path root, Path jar) throws Exception {
        Path other = jarReplacedCopy(root, jar);
        try (URLClassLoader loader = new URLClassLoader(new URL[] {other.toUri().toURL()}, null)) {
            Class<?> agentClass = Class.forName("remold.RemoldAgent", false, loader);
            Path product = Paths.get(agentClass.getProtectionDomain().getCodeSource().getLocation().toURI());
            out("loadedProduct", String.valueOf(product));
            check(product.getFileName().toString().equals(other.getFileName().toString()),
                "the class loaded from that product names it as its own code source");
            AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(product, root);
            report("loaded", stamped);
            check(stamped.verdict == AgentFreshness.Verdict.STALE,
                "the product that was actually loaded but not built here is judged STALE (reason="
                    + stamped.reason + ")");
        }
        AgentFreshness.StampVerdict genuine = AgentFreshness.inspect(jar, root);
        check(genuine.verdict == AgentFreshness.Verdict.FRESH,
            "while the product this workspace built is judged FRESH, so the row is not red for being unable to judge");
    }

    /** Nothing can be named, read, or compared: INCONCLUSIVE, and never a pass. */
    static void unknownProduct(Path root, Path jar) throws Exception {
        AgentFreshness.StampVerdict named = AgentFreshness.inspect(null, root);
        report("null", named);
        check(named.verdict == AgentFreshness.Verdict.INCONCLUSIVE,
            "an unlocatable product is INCONCLUSIVE, never FRESH (reason=" + named.reason + ")");
        check(!named.verdict.isFresh(), "and INCONCLUSIVE does not pass");
        AgentFreshness.StampVerdict absent = AgentFreshness.inspect(work.resolve("never-built.jar"), root);
        check(absent.verdict == AgentFreshness.Verdict.INCONCLUSIVE,
            "a product path that does not exist is INCONCLUSIVE (reason=" + absent.reason + ")");
        Path stripped = rewriteJar(jar, work.resolve("stamp-stripped.jar"), Map.of(),
            java.util.Set.of(AgentFreshness.STAMP_ENTRY));
        AgentFreshness.StampVerdict noStamp = AgentFreshness.inspect(stripped, root);
        report("stripped", noStamp);
        check(noStamp.verdict == AgentFreshness.Verdict.INCONCLUSIVE,
            "a jar whose stamp entry was removed cannot be identified: INCONCLUSIVE (reason=" + noStamp.reason + ")");
        check(!noStamp.verdict.isFresh(), "and a stamp-less product never counts as a pass");
        AgentFreshness.StampVerdict directory = AgentFreshness.inspect(root.resolve("tests/build/classes/java/main"), root);
        check(directory.verdict == AgentFreshness.Verdict.INCONCLUSIVE,
            "a directory product without a stamp cannot be identified either (reason=" + directory.reason + ")");
        canonical(null, root);
    }

    /**
     * REVERSE CONTROL: the jar bytes are the ones this workspace just built, but the stamp inside it belongs
     * to another build. The stamp must reject it, and the canonical diagnostic must still be green - that is
     * the proof that the red is produced by the stamp rather than by a weaker gate that rejected first.
     */
    static void staleStamp(Path root, Path jar, String jarStamp) throws Exception {
        String text = setField(jarStamp, "stamp.git.sha", "2222222222222222222222222222222222222222");
        text = setField(text, "stamp.class.remold/RemoldAgent.class.post", shaFull(new byte[] {1, 2, 3}));
        text = setField(text, "stamp.class.remold/ref/InitFix.class.post", shaFull(new byte[] {4, 5, 6}));
        Path product = rewriteJar(jar, work.resolve("stale-stamp.jar"), Map.of(AgentFreshness.STAMP_ENTRY,
            text.getBytes("UTF-8")));
        AgentFreshness.StampVerdict stamped = AgentFreshness.inspect(product, root);
        report("stale", stamped);
        check(stamped.verdict == AgentFreshness.Verdict.STALE,
            "a product carrying a stamp that does not describe it is judged STALE");
        check("product".equals(stamped.reason),
            "and exactly the product axis fires (reason=" + stamped.reason + ")");
        check(!shaFull(entry(product, "remold/ref/InitFix.class")).equals(stamped.readings.get(
                "stamp.class.remold/ref/InitFix.class.expected")),
            "the reading shows the jar's bytes differ from what its stamp claims");
        AgentFreshness.Verdict canonical = canonical(product, root);
        check(canonical == AgentFreshness.Verdict.FRESH,
            "while the canonical diagnostic on the very same product is FRESH, so the red comes from the stamp");
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    /** A sibling copy of the real jar modified into "a different build" (see {@link #jarReplaced}). */
    static Path jarReplacedCopy(Path root, Path jar) throws Exception {
        byte[] agent = entry(jar, "remold/RemoldAgent.class");
        String text = setField(stampText(jar), "stamp.sources.fingerprint",
            shaFull("another build entirely".getBytes("UTF-8")));
        text = setField(text, "stamp.class.remold/RemoldAgent.class.post", shaFull(withExtraField(agent, "otherBuild")));
        text = setField(text, "stamp.class.remold/RemoldAgent.class.pre", shaFull(withExtraField(agent, "otherBuild")));
        Map<String, byte[]> replacements = new LinkedHashMap<>();
        replacements.put("remold/RemoldAgent.class", withExtraField(agent, "otherBuild"));
        replacements.put(AgentFreshness.STAMP_ENTRY, text.getBytes("UTF-8"));
        return rewriteJar(jar, work.resolve("other-build.jar"), replacements);
    }

    /** Records the row's judgement-under-test as the primary reading and prints its full detail. */
    static void report(String prefix, AgentFreshness.StampVerdict stamped) {
        if (primaryStamp == null) {
            primaryStamp = String.valueOf(stamped.verdict);
            primaryReason = stamped.reason;
        }
        out(prefix + ".stamp.verdict", stamped.verdict);
        out(prefix + ".stamp.reason", stamped.reason);
        for (Map.Entry<String, String> reading : stamped.readings.entrySet()) {
            out(prefix + ".readout." + reading.getKey(), reading.getValue());
        }
    }

    /** Diagnostic reading only (never part of the verdict): relocation-normalised text comparison. */
    static AgentFreshness.Verdict canonical(Path product, Path root) {
        AgentFreshness.Verdict verdict = AgentFreshness.canonicalVerdict(product, root);
        if (primaryCanonical == null) primaryCanonical = String.valueOf(verdict);
        out("canonical.verdict", verdict);
        return verdict;
    }

    /** Adds a field to a class, i.e. produces the bytecode of a *different* version of the same class. */
    static byte[] withExtraField(byte[] classBytes, String fieldName) {
        org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(classBytes);
        org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
        reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
            @Override
            public void visitEnd() {
                visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC, fieldName, "I", null, null).visitEnd();
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    /**
     * Rewrites a method body only (one NOP at the head of the first non-constructor method): the API, the
     * constants and every descriptor stay identical, so a canonical text comparison cannot see it while the
     * raw bytes and the sha256 of the class both change.
     */
    static byte[] withNopInMethodBody(byte[] classBytes) {
        org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(classBytes);
        org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
        boolean[] injected = {false};
        reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9, writer) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
                                                               String signature, String[] exceptions) {
                org.objectweb.asm.MethodVisitor delegate = super.visitMethod(access, name, desc, signature, exceptions);
                if (delegate == null || injected[0] || name.startsWith("<")) return delegate;
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (!injected[0]) {
                            super.visitInsn(org.objectweb.asm.Opcodes.NOP);
                            injected[0] = true;
                        }
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    static String stampText(Path jar) throws Exception {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(AgentFreshness.STAMP_ENTRY);
            if (entry == null) return null;
            try (InputStream in = zip.getInputStream(entry)) {
                return new String(in.readAllBytes(), "UTF-8");
            }
        }
    }

    static Path rewriteJar(Path source, Path target, Map<String, byte[]> replacements) throws Exception {
        return rewriteJar(source, target, replacements, java.util.Set.of());
    }

    /** Copies the jar, replacing (or adding) `replacements` and dropping `removed`; entry order is preserved. */
    static Path rewriteJar(Path source, Path target, Map<String, byte[]> replacements,
                           java.util.Set<String> removed) throws Exception {
        try (ZipFile zip = new ZipFile(source.toFile());
             ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(target))) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (replacements.containsKey(entry.getName()) || removed.contains(entry.getName())) continue;
                out.putNextEntry(new ZipEntry(entry.getName()));
                if (!entry.isDirectory()) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        copy(in, out);
                    }
                }
                out.closeEntry();
            }
            for (Map.Entry<String, byte[]> replacement : replacements.entrySet()) {
                out.putNextEntry(new ZipEntry(replacement.getKey()));
                out.write(replacement.getValue());
                out.closeEntry();
            }
        }
        return target;
    }

    static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
    }

    /** Replaces `<key>=<anything>` with `<key>=<value>`, appending the field when it is absent. */
    static String setField(String stampText, String key, String value) {
        StringBuilder sb = new StringBuilder();
        boolean replaced = false;
        for (String line : stampText.split("\n")) {
            if (line.isEmpty()) continue;
            int equals = line.indexOf('=');
            if (equals > 0 && line.substring(0, equals).equals(key)) {
                sb.append(key).append('=').append(value).append('\n');
                replaced = true;
            } else {
                sb.append(line).append('\n');
            }
        }
        if (!replaced) sb.append(key).append('=').append(value).append('\n');
        return sb.toString();
    }

    static byte[] entry(Path jar, String name) throws Exception {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) throw new IllegalStateException("no " + name + " in " + jar);
            try (InputStream in = zip.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    static String sha(byte[] bytes) throws Exception {
        return shaFull(bytes).substring(0, 12);
    }

    static String shaFull(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    static void deleteTree(Path path) {
        try (java.util.stream.Stream<Path> stream = Files.walk(path)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Throwable ignored) {
                    // best effort
                }
            });
        } catch (Throwable ignored) {
            // best effort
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

    static String MODE = "af1";
}
