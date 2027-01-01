package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import remold.util.CRC64;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentWatchCoordinatorArchiveCaseTest {

	private static byte[] minimalClassBytes(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void writeArchiveWithClass(Path archivePath, String internalName) throws IOException {
		try (OutputStream os = Files.newOutputStream(archivePath);
		     ZipOutputStream zos = new ZipOutputStream(os)) {
			zos.putNextEntry(new ZipEntry(internalName + ".class"));
			zos.write(minimalClassBytes(internalName));
			zos.closeEntry();
		}
	}

	@Test
	void initialWatchDirScanMatchesUppercaseArchiveExtensionsAndSkipsDirectories(@TempDir Path tempDir) throws Exception {
		Path root = tempDir.toAbsolutePath().normalize();
		String suffix = UUID.randomUUID().toString().replace("-", "");
		String upperJarClass = "remold.test.archivecase.UpperJarTarget_" + suffix;
		String mixedZipClass = "remold.test.archivecase.MixedZipTarget_" + suffix;
		String nestedJarClass = "remold.test.archivecase.NestedJarIgnored_" + suffix;

		long upperKey = CRC64.hashString(upperJarClass);
		long mixedKey = CRC64.hashString(mixedZipClass);
		long nestedKey = CRC64.hashString(nestedJarClass);

		writeArchiveWithClass(root.resolve("MOD.JAR"), upperJarClass.replace('.', '/'));
		writeArchiveWithClass(root.resolve("Bundle.ZiP"), mixedZipClass.replace('.', '/'));
		Path nestedDir = Files.createDirectory(root.resolve("nested"));
		writeArchiveWithClass(nestedDir.resolve("SUB.JAR"), nestedJarClass.replace('.', '/'));
		// A directory whose name ends with .JAR must be skipped rather than opened as a ZipInputStream
		Files.createDirectory(root.resolve("fake_dir.JAR"));

		Set<Path> prevDirs = new HashSet<>(RemoldAgent.activeWatchDirs);
		Set<Path> prevJars = new HashSet<>(RemoldAgent.activeWatchJars);
		Set<Path> prevPending;
		synchronized (RemoldAgent.pendingChanges) {
			prevPending = new HashSet<>(RemoldAgent.pendingChanges);
		}
		Locale prevLocale = Locale.getDefault();

		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.add(root);
			RemoldAgent.activeWatchJars.clear();

			AgentWatchCoordinator.initializeAgentState(new Class<?>[0]);

			synchronized (RemoldAgent.fileDiskHashes) {
				assertTrue(RemoldAgent.fileDiskHashes.containsKey(upperKey),
					"Top-level .JAR archive in watch dir must be scanned during initializeAgentState");
				assertTrue(RemoldAgent.fileDiskHashes.containsKey(mixedKey),
					"Top-level .ZiP archive in watch dir must be scanned during initializeAgentState");
				assertFalse(RemoldAgent.fileDiskHashes.containsKey(nestedKey),
					"Nested archive below watch root (depth > 1) must not be scanned");
			}
		} finally {
			Locale.setDefault(prevLocale);
			RemoldAgent.activeWatchDirs.clear();
			RemoldAgent.activeWatchDirs.addAll(prevDirs);
			RemoldAgent.activeWatchJars.clear();
			RemoldAgent.activeWatchJars.addAll(prevJars);
			synchronized (RemoldAgent.pendingChanges) {
				RemoldAgent.pendingChanges.clear();
				RemoldAgent.pendingChanges.addAll(prevPending);
			}
		}
	}
}
