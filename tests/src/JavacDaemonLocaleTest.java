import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JavacDaemonLocaleTest {

	@Test
	void choosesExecutableIndependentlyOfLocale(@TempDir Path bin) throws Exception {
		Path windowsJava = Files.createFile(bin.resolve("java.exe"));
		Path unixJava = Files.createFile(bin.resolve("java"));
		Method javaFor = JavacDaemon.class.getDeclaredMethod("javaFor", String.class);
		javaFor.setAccessible(true);
		Locale previousLocale = Locale.getDefault();
		Locale previousDisplay = Locale.getDefault(Locale.Category.DISPLAY);
		Locale previousFormat = Locale.getDefault(Locale.Category.FORMAT);
		String previousOs = System.getProperty("os.name");
		try {
			Locale.setDefault(Locale.ROOT);
			System.setProperty("os.name", "WINDOWS");
			assertEquals(windowsJava.toFile(), (File) javaFor.invoke(null, bin.resolve("javac.exe").toString()));

			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			assertEquals(windowsJava.toFile(), (File) javaFor.invoke(null, bin.resolve("javac.exe").toString()));
			System.setProperty("os.name", "LINUX");
			assertEquals(unixJava.toFile(), (File) javaFor.invoke(null, bin.resolve("javac").toString()));
		} finally {
			Locale.setDefault(previousLocale);
			Locale.setDefault(Locale.Category.DISPLAY, previousDisplay);
			Locale.setDefault(Locale.Category.FORMAT, previousFormat);
			if (previousOs == null) System.clearProperty("os.name");
			else System.setProperty("os.name", previousOs);
		}
	}
}
