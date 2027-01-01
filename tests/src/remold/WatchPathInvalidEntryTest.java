package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WatchPathInvalidEntryTest {
	@Test
	void invalidPathDoesNotDiscardFollowingValidEntries(@TempDir Path tempDir) throws IOException {
		Path dir = Files.createDirectory(tempDir.resolve("classes")).toAbsolutePath().normalize();
		Path jar = Files.createFile(tempDir.resolve("app.jar")).toAbsolutePath().normalize();
		String invalid = "bad" + (char) 0 + "path";
		Set<Path> dirs = new HashSet<>();
		Set<Path> jars = new HashSet<>();

		WatchPathRegistry.parse(String.join(File.pathSeparator,
			invalid, dir.toString(), invalid, jar.toString()), dirs, jars);

		assertTrue(dirs.contains(dir));
		assertEquals(Set.of(jar), jars);
	}
}
