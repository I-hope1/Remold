package io.github.ihope1.remold.gradle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RemoldConfigSyncTest {

    @Test
    void replacesDifferentJarWithSameSizeAndTimestamp(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("source.jar");
        Path destination = dir.resolve("local.jar");
        Files.writeString(source, "new-jar");
        Files.writeString(destination, "old-jar");
        FileTime timestamp = FileTime.fromMillis(1_700_000_000_000L);
        Files.setLastModifiedTime(source, timestamp);
        Files.setLastModifiedTime(destination, timestamp);

        // Equal size and timestamp do not prove that reproducibly built jars are identical.
        assertEquals("old-jar", Files.readString(destination));
        assertEquals(destination.toFile(), RemoldConfigResolver.syncIntoLocalRemold(source.toFile(), destination.toFile()));
        assertEquals("new-jar", Files.readString(destination));

        // An unchanged copy remains usable on the next sync.
        assertEquals(destination.toFile(), RemoldConfigResolver.syncIntoLocalRemold(source.toFile(), destination.toFile()));
        assertEquals("new-jar", Files.readString(destination));
    }
}
