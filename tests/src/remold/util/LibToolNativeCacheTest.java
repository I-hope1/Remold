package remold.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class LibToolNativeCacheTest {

	@Test
	void writeNativeLibraryOverwritesSameLengthStaleBytes(@TempDir Path tempDir) throws Exception {
		byte[] v1 = "NATIVE_LIB_V1_SAME_LEN".getBytes(StandardCharsets.UTF_8);
		byte[] v2 = "NATIVE_LIB_V2_SAME_LEN".getBytes(StandardCharsets.UTF_8);

		File first = LibTool.writeNativeLibrary(tempDir.toFile(), "libtest_remold.so", v1);
		assertNotNull(first);
		assertArrayEquals(v1, Files.readAllBytes(first.toPath()));

		File second = LibTool.writeNativeLibrary(tempDir.toFile(), "libtest_remold.so", v2);
		assertNotNull(second);
		assertArrayEquals(v2, Files.readAllBytes(second.toPath()),
			"cached native library with identical length but different bytes must be overwritten");
	}
}
