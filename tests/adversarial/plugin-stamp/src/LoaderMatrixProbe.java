import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * K1 loader matrix probe: one JVM, one loaded anchor class, seven readings of "where did it come from".
 *
 * <p>The readings are deliberately produced by different mechanisms so that a conflict cannot be averaged away:</p>
 * <ol>
 *   <li>{@code ClassLoader} class and name (who defined it);</li>
 *   <li>{@code ProtectionDomain.CodeSource} location and protocol (what the VM recorded);</li>
 *   <li>the class's own {@code getResource} URL (what the resource path says);</li>
 *   <li>{@code AgentFreshness.resolvePluginOrigin()} — the production locator used by the judgement under test;</li>
 *   <li>the sha256 of the anchor entry recomputed from the container that (4) resolved;</li>
 *   <li>the {@code -Xlog:class+load} line the JVM itself wrote for this class (native define-time record);</li>
 *   <li>the behaviour compiled into the loaded bytes (fixture variants return different strings).</li>
 * </ol>
 *
 * <p>This class prints readings only. It never decides PASS/FAIL and never writes a verdict: the caller compares
 * the readings and labels a conflict {@code INCONCLUSIVE}. Default package so it can call the default-package
 * judgement library instead of copying it.</p>
 */
public final class LoaderMatrixProbe {

	private static final String ANCHOR_FQCN = "remold.mixin.MixinHotSwap";
	private static final String ANCHOR_ENTRY = "remold/mixin/MixinHotSwap.class";

	private LoaderMatrixProbe() { }

	public static void main(String[] args) throws Exception {
		String xlogPath = args.length > 0 ? args[0] : "-";
		out("matrix.javaVersion", System.getProperty("java.version"));
		out("matrix.vmName", System.getProperty("java.vm.name"));
		out("matrix.inputArguments",
			String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
		out("matrix.classpath", System.getProperty("java.class.path"));
		out("matrix.pluginJars", System.getProperty("remold.plugin.jars", "<unset>"));

		Class<?> anchor;
		try {
			anchor = Class.forName(ANCHOR_FQCN, false, LoaderMatrixProbe.class.getClassLoader());
		} catch (Throwable t) {
			out("matrix.present", false);
			out("matrix.note", t.getClass().getName() + ": " + t.getMessage());
			return;
		}
		out("matrix.present", true);

		ClassLoader loader = anchor.getClassLoader();
		out("matrix.loaderClass", loader == null ? "<bootstrap>" : loader.getClass().getName());
		out("matrix.loaderName", loader == null ? "<bootstrap>" : String.valueOf(loader.getName()));

		String codeSource = "none";
		String codeSourceProtocol = "none";
		try {
			CodeSource cs = anchor.getProtectionDomain() == null ? null : anchor.getProtectionDomain().getCodeSource();
			if (cs != null && cs.getLocation() != null) {
				codeSource = cs.getLocation().toString();
				codeSourceProtocol = cs.getLocation().getProtocol();
			}
		} catch (Throwable t) {
			codeSource = "unreadable:" + t.getClass().getSimpleName();
		}
		out("matrix.codeSource", codeSource);
		out("matrix.codeSourceProtocol", codeSourceProtocol);

		String classResource = "none";
		try {
			URL url = anchor.getResource("/" + ANCHOR_ENTRY);
			if (url != null) classResource = url.toString();
		} catch (Throwable t) {
			classResource = "unreadable:" + t.getClass().getSimpleName();
		}
		out("matrix.classResource", classResource);

		AgentFreshness.Resolution resolution = AgentFreshness.resolvePluginOrigin();
		out("matrix.origin", resolution.origin == null ? "unknown" : resolution.origin.toString());
		out("matrix.origin.via", resolution.via);
		out("matrix.origin.detail", resolution.detail);

		// Reading 5: recompute the anchor entry hash from the container the production locator resolved.
		if (resolution.origin != null) {
			try {
				byte[] bytes = readEntry(resolution.origin, ANCHOR_ENTRY);
				out("matrix.origin.entry.sha256", bytes == null ? "missing" : sha256(bytes));
				out("matrix.origin.entry.size", bytes == null ? -1 : bytes.length);
			} catch (Throwable t) {
				out("matrix.origin.entry.sha256", "unreadable:" + t.getClass().getSimpleName());
			}
		} else {
			out("matrix.origin.entry.sha256", "unknown");
		}

		out("matrix.xlogSource", xlogSource(xlogPath));

		String behaviour = "<absent>";
		try {
			Method source = anchor.getDeclaredMethod("source");
			source.setAccessible(true);
			behaviour = String.valueOf(source.invoke(null));
		} catch (NoSuchMethodException e) {
			behaviour = "<absent:not-a-fixture>";
		} catch (Throwable t) {
			behaviour = "<thrown:" + t.getClass().getSimpleName() + ">";
		}
		out("matrix.behaviour", behaviour);
	}

	/** The define-time source the JVM logged for the anchor class, verbatim. */
	private static String xlogSource(String xlogPath) {
		if (xlogPath == null || "-".equals(xlogPath)) return "<no-xlog>";
		try {
			List<String> lines = Files.readAllLines(Path.of(xlogPath));
			for (String line : lines) {
				int at = line.indexOf(ANCHOR_FQCN + " source: ");
				if (at >= 0) return line.substring(at + ANCHOR_FQCN.length() + " source: ".length()).trim();
			}
			return "<absent>";
		} catch (Throwable t) {
			return "<unreadable:" + t.getClass().getSimpleName() + ">";
		}
	}

	/** Entry bytes from a jar or a directory container. */
	private static byte[] readEntry(Path container, String entry) throws Exception {
		if (Files.isRegularFile(container)) {
			try (ZipFile zip = new ZipFile(container.toFile())) {
				ZipEntry found = zip.getEntry(entry);
				if (found == null) return null;
				try (InputStream in = zip.getInputStream(found)) {
					return in.readAllBytes();
				}
			}
		}
		Path file = container.resolve(entry);
		return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
	}

	private static String sha256(byte[] bytes) throws Exception {
		StringBuilder sb = new StringBuilder();
		for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) sb.append(String.format("%02x", b));
		return sb.toString();
	}

	private static void out(String key, Object value) {
		System.out.println("OBS " + key + " = " + value);
	}
}
