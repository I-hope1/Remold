import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * K1 system-class-loader fixture: makes the two source readings disagree on purpose, so the production locator
 * ({@code AgentFreshness.resolvePluginOrigin()}) can be observed on inputs a plain classpath cannot produce.
 *
 * <p>Launched with {@code -Djava.system.class.loader=<this class>}, so it <b>is</b> the loader that defines the
 * anchor class and the judgement library sees the fixture the way it would see a plugin loaded by a real host.
 * Everything that is not the anchor is resolved from {@code java.class.path} by the {@link URLClassLoader} base,
 * so the probe and the judgement library still load normally.</p>
 *
 * <p>Modes ({@code -Dk1.mode}):</p>
 * <ul>
 *   <li>{@code conflict} — the anchor bytes come from the JAR ({@code -Dk1.jar}) while its {@code CodeSource}
 *       points at the directory ({@code -Dk1.dir}) and {@code getResource} answers with the JAR URL: one class,
 *       two containers;</li>
 *   <li>{@code nosource} — the anchor is defined without a {@code ProtectionDomain} and no resource is answered:
 *       neither reading can name a container.</li>
 * </ul>
 *
 * <p>Read-only towards the products: only the two paths given by system properties are read.</p>
 */
public final class SystemLoaderFixture extends URLClassLoader {

	private static final String ANCHOR_FQCN = "remold.mixin.MixinHotSwap";
	private static final String ANCHOR_ENTRY = "remold/mixin/MixinHotSwap.class";
	/**
	 * The judgement library must be defined by this loader, not by the built-in application loader: the production
	 * locator asks {@code AgentFreshness.class.getClassLoader()} for the anchor, so a library loaded elsewhere would
	 * look for the anchor in the wrong place and report "anchor class not loaded" instead of the fixture's conflict.
	 */
	private static final List<String> OWNED = List.of("AgentFreshness", "PluginStampProbe");

	private final String mode;
	private final Path jar;
	private final Path dir;

	/** Required signature for {@code -Djava.system.class.loader}. */
	public SystemLoaderFixture(ClassLoader parent) {
		super("k1-fixture", classpathUrls(), parent);
		this.mode = System.getProperty("k1.mode", "conflict");
		this.jar = Path.of(System.getProperty("k1.jar", ""));
		this.dir = Path.of(System.getProperty("k1.dir", ""));
	}

	private static URL[] classpathUrls() {
		List<URL> urls = new ArrayList<>();
		for (String entry : System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)) {
			if (entry.isBlank()) continue;
			try {
				urls.add(Path.of(entry).toUri().toURL());
			} catch (Exception ignored) {
				// An unparsable classpath entry cannot hold the probe; skipping it cannot hide the anchor.
			}
		}
		return urls.toArray(new URL[0]);
	}

	@Override
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
		synchronized (getClassLoadingLock(name)) {
			Class<?> loaded = findLoadedClass(name);
			if (loaded == null) {
				if (ANCHOR_FQCN.equals(name)) {
					loaded = defineAnchor(name);
				} else if (owned(name)) {
					loaded = defineOwned(name);
				} else {
					loaded = super.loadClass(name, false);
				}
			}
			if (resolve) resolveClass(loaded);
			return loaded;
		}
	}

	private Class<?> defineAnchor(String name) {
		try {
			byte[] bytes = readJarEntry();
			if ("nosource".equals(mode)) {
				// No ProtectionDomain: the JVM records a domain whose CodeSource is null.
				return defineClass(name, bytes, 0, bytes.length);
			}
			CodeSource codeSource = new CodeSource(dir.toUri().toURL(), (Certificate[]) null);
			ProtectionDomain domain = new ProtectionDomain(codeSource, null, this, null);
			return defineClass(name, bytes, 0, bytes.length, domain);
		} catch (Exception e) {
			throw new IllegalStateException("k1 fixture could not define " + name, e);
		}
	}

	/** Define one of the judgement-library classes here, so it asks this loader about the anchor. */
	/** The library and every nested type of it: mixing loaders breaks package-private access. */
	private static boolean owned(String name) {
		for (String root : OWNED) {
			if (name.equals(root) || name.startsWith(root + "$")) return true;
		}
		return false;
	}

	private Class<?> defineOwned(String name) {
		try {
			byte[] bytes = readClasspathClass(name);
			if (bytes == null) throw new ClassNotFoundException(name + " is not on the classpath");
			CodeSource codeSource = new CodeSource(Path.of(System.getProperty("java.class.path", ".")
				.split(java.io.File.pathSeparator)[0]).toUri().toURL(), (Certificate[]) null);
			ProtectionDomain domain = new ProtectionDomain(codeSource, null, this, null);
			return defineClass(name, bytes, 0, bytes.length, domain);
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException(e);
		} catch (Exception e) {
			throw new IllegalStateException("k1 fixture could not define " + name, e);
		}
	}

	private byte[] readClasspathClass(String name) throws Exception {
		String entry = name.replace('.', '/') + ".class";
		for (String cpEntry : System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)) {
			if (cpEntry.isBlank()) continue;
			Path path = Path.of(cpEntry);
			if (Files.isDirectory(path)) {
				Path file = path.resolve(entry);
				if (Files.isRegularFile(file)) return Files.readAllBytes(file);
			} else if (Files.isRegularFile(path)) {
				try (ZipFile zip = new ZipFile(path.toFile())) {
					ZipEntry found = zip.getEntry(entry);
					if (found != null) {
						try (InputStream in = zip.getInputStream(found)) {
							return in.readAllBytes();
						}
					}
				}
			}
		}
		return null;
	}

	/** The anchor's resource path answers with the JAR (conflict) or with nothing (nosource). */
	@Override
	public URL getResource(String name) {
		if (ANCHOR_ENTRY.equals(stripSlash(name))) {
			if ("nosource".equals(mode)) return null;
			try {
				return new URL("jar:" + jar.toUri().toURL() + "!/" + ANCHOR_ENTRY);
			} catch (Exception e) {
				return null;
			}
		}
		return super.getResource(name);
	}

	@Override
	public InputStream getResourceAsStream(String name) {
		URL url = getResource(name);
		if (url == null) return null;
		try {
			return url.openStream();
		} catch (Exception e) {
			return null;
		}
	}

	private static String stripSlash(String name) {
		return name.startsWith("/") ? name.substring(1) : name;
	}

	private byte[] readJarEntry() throws Exception {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(ANCHOR_ENTRY);
			if (entry == null) throw new IllegalStateException("no " + ANCHOR_ENTRY + " in " + jar);
			try (InputStream in = zip.getInputStream(entry)) {
				return in.readAllBytes();
			}
		}
	}

	/** Kept so a missing directory shows up as a compile-time-visible reference rather than a silent typo. */
	static boolean dirHasAnchor(Path dir) {
		return Files.isRegularFile(dir.resolve(ANCHOR_ENTRY));
	}
}
