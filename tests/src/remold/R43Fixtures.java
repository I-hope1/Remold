package remold;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import javax.tools.ToolProvider;

/**
 * Shared fixtures for the risk-43 regression pair. Package-private and assertion-free on purpose: the behavioural
 * assertions must compile against the pre-fix product (that is what makes the red baseline a red <em>assertion</em>
 * rather than a compile error), so nothing here may touch the walk bookkeeping added by the fix.
 */
final class R43Fixtures {

    static final String HOST = "r43e.Victim";
    static final Set<String> BATCH = new LinkedHashSet<>(List.of(HOST));

    private R43Fixtures() {
    }

    /** Compiles one fixture class; local helper because the shared one lives in the default package. */
    static byte[] compileSource(String dotName, String source) throws IOException {
        Path dir = Files.createTempDirectory("r43e-src");
        Path pkg = dir.resolve(dotName.substring(0, dotName.lastIndexOf('.')).replace('.', '/'));
        Files.createDirectories(pkg);
        Path file = dir.resolve(dotName.replace('.', '/') + ".java");
        Files.writeString(file, source);
        Path out = Files.createTempDirectory("r43e-out");
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", out.toString(), "--release", "11", file.toString());
        if (rc != 0) throw new IllegalStateException("fixture does not compile: " + dotName);
        return Files.readAllBytes(out.resolve(dotName.replace('.', '/') + ".class"));
    }

    static byte[] victimWithField() throws IOException {
        return compileSource(HOST, "package r43e;\npublic class Victim { int removed; }\n");
    }

    static byte[] victimWithoutField() throws IOException {
        return compileSource(HOST, "package r43e;\npublic class Victim { }\n");
    }

    static byte[] foreignClass() throws IOException {
        return compileSource("r43e.Locked", "package r43e;\npublic class Locked { }\n");
    }

    /**
     * The minimum {@code Instrumentation} the scan asks for: without it the scanner cannot enumerate the loaded
     * classes that may carry readers, and coverage would be unprovable for a reason unrelated to this batch.
     */
    static Instrumentation stubInstrumentation() {
        return (Instrumentation) Proxy.newProxyInstance(R43Fixtures.class.getClassLoader(),
            new Class<?>[] {Instrumentation.class}, (proxy, method, args) -> {
                if ("isModifiableClass".equals(method.getName())) return Boolean.TRUE;
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            });
    }

    /** Takes read+execute off a directory: the process may not enumerate it, its parent stays fine. */
    static void makeUnenumerable(Path dir) throws IOException {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"));
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            throw new IllegalStateException("this test needs POSIX permission bits to be enforced (run as a"
                + " non-root user): " + dir + " is still enumerable");
        } catch (AccessDeniedException expected) {
            // The scenario is set up: the directory exists and cannot be listed.
        }
    }

    static void makeEnumerable(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (IOException ignored) {
            // Best effort: the caller deletes the tree anyway, and a failed restore shows up as a failing delete.
        }
    }

    static void deleteTree(Path root) {
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // A leftover temp directory is not an assertion.
        }
    }
}
