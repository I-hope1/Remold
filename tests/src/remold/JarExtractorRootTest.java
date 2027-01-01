package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class JarExtractorRootTest {

	@Test
	void resolvesJarAgainstMostSpecificWatchRoot(@TempDir Path tempDir) {
		Path broad = tempDir.resolve("build").toAbsolutePath().normalize();
		Path nested = broad.resolve("classes/java/main");
		Path jar = nested.resolve("app.jar");
		Path expected = nested.resolve("pkg/NewClass.class");
		var previous = new ArrayList<>(RemoldAgent.activeWatchDirs);
		try {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.add(broad);
			RemoldAgent.activeWatchDirs.add(nested);
			assertEquals(expected, JarExtractor.resolveWatchDirPath(jar, "pkg.NewClass"));

			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.add(nested);
			RemoldAgent.activeWatchDirs.add(broad);
			assertEquals(expected, JarExtractor.resolveWatchDirPath(jar, "pkg.NewClass"));
			assertEquals(broad.resolve("pkg/NewClass.class"),
				JarExtractor.resolveWatchDirPath(broad.resolve("other.jar"), "pkg.NewClass"));
			assertNull(JarExtractor.resolveWatchDirPath(tempDir.resolve("direct.jar"), "pkg.NewClass"));
			assertNull(JarExtractor.resolveWatchDirPath(null, "pkg.NewClass"));
		} finally {
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(previous);
		}
	}
}
