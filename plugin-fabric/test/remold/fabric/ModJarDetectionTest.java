package remold.fabric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The classpath fallback that names the in-development mod must never pick up a dependency's metadata:
 * whatever id it returns gets its JARs under {@code run/mods} renamed.
 */
class ModJarDetectionTest {

	private static final String FABRIC = "fabric.mod.json";

	@Test
	void dependencyJarEarlierOnTheClasspathDoesNotWin(@TempDir Path dir) throws IOException {
		Path dependency = jarWith(dir, FABRIC, "{\"id\":\"some_dependency\"}");
		Path project = looseDirWith(dir, FABRIC, "{\"id\":\"my_mod\"}");

		assertEquals("my_mod", detect(dependency, project));
	}

	@Test
	void dependencyJarAloneIsNotTheProject(@TempDir Path dir) throws IOException {
		Path dependency = jarWith(dir, FABRIC, "{\"id\":\"some_dependency\"}");

		assertNull(detect(dependency), "no loose metadata means no id, so nothing gets quarantined");
	}

	@Test
	void dependencyFabricJsonDoesNotPreemptLooseToml(@TempDir Path dir) throws IOException {
		Path dependency = jarWith(dir, FABRIC, "{\"id\":\"some_dependency\"}");
		Path project = looseDirWith(dir, "META-INF/neoforge.mods.toml", "[[mods]]\nmodId=\"my_mod\"\n");

		assertEquals("my_mod", detect(dependency, project));
	}

	private static String detect(Path... classpath) throws IOException {
		URL[] urls = new URL[classpath.length];
		for (int i = 0; i < classpath.length; i++) urls[i] = classpath[i].toUri().toURL();
		// null parent: only the entries listed here are visible, not the test runtime's own classpath
		try (URLClassLoader loader = new URLClassLoader(urls, null)) {
			return ModJarInspector.modIdFromLooseResources(loader);
		}
	}

	private static Path jarWith(Path dir, String entry, String content) throws IOException {
		Path jar = dir.resolve("dependency.jar");
		try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
			out.putNextEntry(new JarEntry(entry));
			out.write(content.getBytes(StandardCharsets.UTF_8));
			out.closeEntry();
		}
		return jar;
	}

	private static Path looseDirWith(Path dir, String entry, String content) throws IOException {
		Path root = dir.resolve("resources");
		Path file = root.resolve(entry);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
		return root;
	}
}
