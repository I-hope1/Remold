package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class WatchPathRegistryArchiveTest {
	@Test
	void parsesArchiveExtensionsRegardlessOfCase(@TempDir Path root) throws Exception {
		Path lower = Files.createFile(root.resolve("lower.jar"));
		Path jar = Files.createFile(root.resolve("upper.JAR"));
		Path zip = Files.createFile(root.resolve("mixed.ZIP"));
		Path other = Files.createFile(root.resolve("other.txt"));
		Path missing = root.resolve("missing.JAR");
		Set<Path> dirs = new LinkedHashSet<>();
		Set<Path> archives = new LinkedHashSet<>();
		Locale previous = Locale.getDefault();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			WatchPathRegistry.parse(String.join(File.pathSeparator, lower.toString(), jar.toString(),
				zip.toString(), other.toString(), missing.toString()), dirs, archives);
		} finally {
			Locale.setDefault(previous);
		}
		assertEquals(Set.of(lower.toAbsolutePath().normalize(), jar.toAbsolutePath().normalize(),
			zip.toAbsolutePath().normalize()), archives);
		assertFalse(archives.contains(other));
		assertFalse(archives.contains(missing));
	}
}
