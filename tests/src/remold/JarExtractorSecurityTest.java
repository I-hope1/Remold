package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JarExtractor} 路径安全回归测试：验证归档条目不会发生 Zip Slip 目录穿越。
 */
class JarExtractorSecurityTest {

	@Test
	void resolveSafeEntryPathRejectsTraversalAndAbsolutePaths(@TempDir Path baseDir) {
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, null));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, ""));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "../evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "a/../../evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "..\\evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "a\\..\\..\\evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "/tmp/evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "\\tmp\\evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "C:/evil.class"));
		assertNull(JarExtractor.resolveSafeEntryPath(baseDir, "."));

		Path safe = JarExtractor.resolveSafeEntryPath(baseDir, "com/example/Good.class");
		assertNotNull(safe);
		assertTrue(safe.startsWith(baseDir.normalize()));
		assertEquals("Good.class", safe.getFileName().toString());
	}

	@Test
	void extractSkipsTraversalEntriesAndExtractsValidClass(@TempDir Path workDir) throws IOException {
		Path jarFile = workDir.resolve("mixed.jar");
		String escapeMarker = "remold-zipslip-escape-" + System.nanoTime() + ".class";
		try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jarFile))) {
			zos.putNextEntry(new ZipEntry("../../" + escapeMarker));
			zos.write("escape-unix".getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();

			zos.putNextEntry(new ZipEntry("..\\..\\" + escapeMarker));
			zos.write("escape-win".getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();

			zos.putNextEntry(new ZipEntry("/tmp/" + escapeMarker));
			zos.write("escape-abs".getBytes(StandardCharsets.UTF_8));
			zos.closeEntry();

			zos.putNextEntry(new ZipEntry("com/example/Valid.class"));
			zos.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
			zos.closeEntry();
		}

		try {
			JarExtractor.extract(jarFile);

			Path tmpRoot = Path.of(System.getProperty("java.io.tmpdir"));
			assertFalse(Files.exists(tmpRoot.resolve(escapeMarker)), "Unix/Windows traversal must not write to tmpRoot");
			assertFalse(Files.exists(Path.of("/tmp", escapeMarker)), "Absolute entry must not write to /tmp");

			List<Path> mapped = JarExtractor.tmpToJar().entrySet().stream()
				.filter(e -> jarFile.equals(e.getValue()))
				.map(e -> e.getKey())
				.toList();
			assertEquals(1, mapped.size());
			assertEquals("Valid.class", mapped.get(0).getFileName().toString());
			assertTrue(Files.exists(mapped.get(0)));
		} finally {
			JarExtractor.tmpToJar().entrySet().removeIf(e -> jarFile.equals(e.getValue()));
			synchronized (RemoldAgent.pendingChanges) {
				RemoldAgent.pendingChanges.removeIf(p -> p.toString().contains("mixed_jar-"));
			}
			synchronized (RemoldAgent.pendingAssetChanges) {
				RemoldAgent.pendingAssetChanges.removeIf(p -> p.toString().contains("mixed_jar-"));
			}
		}
	}
}
