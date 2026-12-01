import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipFile;

/**
 * AF-X01: does the freshness check judge the product the JVM actually loaded?
 *
 * <p>Five distortion shapes, one verdict each. The load-bearing one is {@code relocated-jar}: a normal shadow jar
 * (ASM relocated) MUST be judged fresh, otherwise the whole scheme is a false red and every probe that runs with
 * {@code -javaagent} would fail for the wrong reason. The other four must be judged stale, and "cannot tell" is a
 * separate verdict that never counts as a pass.</p>
 */
public final class AgentFreshnessProbe {

    static final Map<String, String> MODES = new LinkedHashMap<>();
    static int checks;
    static int failures;

    static {
        MODES.put("relocated-jar", "green");
        MODES.put("source-newer-than-jar", "green");
        MODES.put("jar-rebuilt-stale-content", "green");
        MODES.put("jar-replaced", "green");
        MODES.put("wrong-product-loaded", "green");
        MODES.put("unknown-product", "green");
        MODES.put("raw-byte-control", "green");
    }

    public static void main(String[] args) throws Throwable {
        if (args.length >= 1 && "--list-modes".equals(args[0])) {
            MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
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
        byte[] jarBytes = entry(jar, "remold/ref/InitFix.class");
        byte[] builtBytes = Files.readAllBytes(built);

        switch (mode) {
            case "relocated-jar" -> {
                out("jar.canonical", AgentFreshness.canonicalDigest(jarBytes));
                out("build.canonical", AgentFreshness.canonicalDigest(builtBytes));
                check(AgentFreshness.judge(jarBytes, builtBytes) == AgentFreshness.Verdict.FRESH,
                    "a normally relocated release jar is judged FRESH against the build output");
            }
            case "raw-byte-control" -> {
                String rawJar = sha(jarBytes);
                String rawBuilt = sha(builtBytes);
                out("jar.raw", rawJar);
                out("build.raw", rawBuilt);
                check(!rawJar.equals(rawBuilt),
                    "control: raw bytes really do differ, so a raw comparison would be a false red");
                check(AgentFreshness.judge(jarBytes, builtBytes) == AgentFreshness.Verdict.FRESH,
                    "and the canonical judgement is not fooled by that difference");
            }
            case "source-newer-than-jar" -> {
                // The source moved on, the jar did not: the jar's class lacks a field the build output has.
                byte[] newer = withExtraField(builtBytes, "addedAfterTheJarWasBuilt");
                out("stale.canonical", AgentFreshness.canonicalDigest(jarBytes));
                out("newer.canonical", AgentFreshness.canonicalDigest(newer));
                check(AgentFreshness.judge(jarBytes, newer) == AgentFreshness.Verdict.STALE,
                    "a jar that predates the source is judged STALE");
            }
            case "jar-rebuilt-stale-content" -> {
                // The jar was rebuilt, but its content is an older copy of the class.
                byte[] older = withExtraField(builtBytes, "leftOverFromAnEarlierBuild");
                check(AgentFreshness.judge(older, builtBytes) == AgentFreshness.Verdict.STALE,
                    "a rebuilt jar carrying stale content is judged STALE");
            }
            case "jar-replaced" -> {
                byte[] replaced = withExtraField(jarBytes, "smuggledIn");
                check(AgentFreshness.judge(replaced, builtBytes) == AgentFreshness.Verdict.STALE,
                    "a jar replaced behind the build's back is judged STALE");
            }
            case "wrong-product-loaded" -> {
                // The product the JVM actually loaded is not the one this workspace built.
                Path product = AgentFreshness.loadedProduct();
                out("loadedProduct", String.valueOf(product));
                check(product != null, "the probe can name the product it actually loaded");
                byte[] fromProduct = AgentFreshness.readLoaded("remold/ref/InitFix.class", product);
                check(AgentFreshness.judge(fromProduct, builtBytes) == AgentFreshness.Verdict.FRESH,
                    "the class read from that very product matches the build output");
                byte[] other = withExtraField(fromProduct, "differentVersion");
                check(AgentFreshness.judge(other, builtBytes) == AgentFreshness.Verdict.STALE,
                    "a product built from a different version is judged STALE");
            }
            case "unknown-product" -> {
                out("verdict.nullPair", AgentFreshness.judge(null, builtBytes));
                check(AgentFreshness.judge(null, builtBytes) == AgentFreshness.Verdict.INCONCLUSIVE,
                    "an unreadable product is INCONCLUSIVE, never FRESH");
                check(!AgentFreshness.judge(null, builtBytes).isFresh(), "and INCONCLUSIVE does not pass");
            }
            default -> throw new IllegalStateException(mode);
        }
        out("checks", checks);
        out("failures", failures);
        String verdict = failures == 0 ? "GREEN" : "RED";
        out("VERDICT", verdict);
        boolean matches = (failures == 0) == "green".equals(MODES.get(mode));
        out("verdictMatchesDeclaration", matches);
        System.exit(matches ? 0 : 1);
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

    static byte[] entry(Path jar, String name) throws Exception {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            return zip.getInputStream(zip.getEntry(name)).readAllBytes();
        }
    }

    static String sha(byte[] bytes) throws Exception {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.substring(0, 12);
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
