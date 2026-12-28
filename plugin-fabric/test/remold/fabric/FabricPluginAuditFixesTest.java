package remold.fabric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FabricPluginAuditFixesTest {

    @Test
    void devWatchExclusionsMatchesModsDirectoryAndRelativePathsWithoutFalsePositives() {
        assertTrue(DevWatchExclusions.isIgnored(Paths.get("run", "mods")));
        assertTrue(DevWatchExclusions.isIgnored(Paths.get("mods")));
        assertTrue(DevWatchExclusions.isIgnored(Paths.get("mods", "example.jar")));
        assertTrue(DevWatchExclusions.isIgnored(Paths.get("/workspace/run/mods/example.jar")));

        assertFalse(DevWatchExclusions.isIgnored(Paths.get("run", "my-mods", "example.jar")));
        assertFalse(DevWatchExclusions.isIgnored(Paths.get("build", "classes", "java", "main")));
        assertFalse(DevWatchExclusions.isIgnored(null));
    }

    @Test
    void modIdFromLooseResourcesSupportsQuiltModJson(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("quilt.mod.json"),
                "{\"quilt_loader\":{\"id\":\"quilt_demo\"}}", StandardCharsets.UTF_8);

        try (URLClassLoader cl = new URLClassLoader(new URL[]{tempDir.toUri().toURL()}, null)) {
            assertEquals("quilt_demo", ModJarInspector.modIdFromLooseResources(cl));
        }
    }

    @Test
    void quarantineAvoidsFilenameCollisionWithinSameMillisecond(@TempDir Path tempDir) throws Exception {
        Path jar1 = tempDir.resolve("demo.jar");
        Files.writeString(jar1, "v1", StandardCharsets.UTF_8);
        Path q1 = ModJarInspector.quarantine(jar1);
        assertNotNull(q1);

        Path jar2 = tempDir.resolve("demo.jar");
        Files.writeString(jar2, "v2", StandardCharsets.UTF_8);
        Path q2 = ModJarInspector.quarantine(jar2);
        assertNotNull(q2);

        Path jar3 = tempDir.resolve("demo.jar");
        Files.writeString(jar3, "v3", StandardCharsets.UTF_8);
        Path q3 = ModJarInspector.quarantine(jar3);
        assertNotNull(q3);

        assertTrue(Files.exists(q1));
        assertTrue(Files.exists(q2));
        assertTrue(Files.exists(q3));
    }
}
