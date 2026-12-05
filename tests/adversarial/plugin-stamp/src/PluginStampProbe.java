import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Row driver for the plugin-stamp carrier.
 *
 * <p>Two jobs, kept strictly apart:</p>
 * <ul>
 *   <li>{@code judge} calls the judgement under test ({@link AgentFreshness#inspect(AgentFreshness.ProductProfile,
 *       Path, Path)}) and prints what it decided. Its output is <b>never</b> used as the Oracle of a row.</li>
 *   <li>{@code stamp} / {@code entries} / {@code entrysha} / {@code locate} recompute facts from the product with
 *       their own code (zip enumeration, sha256, {@code CodeSource} strings). Those readings are the Oracle: they
 *       can disagree with the judgement, which is the whole point of printing them separately.</li>
 * </ul>
 *
 * <p>Default package on purpose: it calls the default-package judgement library directly instead of growing a
 * second copy of it.</p>
 */
public final class PluginStampProbe {

	private static final String STAMP_ENTRY = "META-INF/remold-build-stamp";
	private static final String MANIFEST_ENTRY = "META-INF/MANIFEST.MF";

	private PluginStampProbe() { }

	public static void main(String[] args) throws Exception {
		String mode = args.length > 0 ? args[0] : "--list";
		switch (mode) {
			case "--list" -> {
				for (String m : List.of("judge", "judgePlugin", "stamp", "entries", "entrysha", "locate")) out("mode", m);
			}
			case "judge" -> judge(args[1], Path.of(args[2]));
			case "stamp" -> stamp(Path.of(args[1]));
			case "entries" -> entries(Path.of(args[1]));
			case "entrysha" -> entrySha(Path.of(args[1]), args[2]);
			case "locate" -> locate();
			case "judgePlugin" -> judgePlugin();
			default -> {
				System.err.println("unknown mode " + mode);
				System.exit(64);
			}
		}
	}

	/** The judgement under test. */
	private static void judge(String profileName, Path product) {
		AgentFreshness.ProductProfile profile = "agent".equals(profileName)
			? AgentFreshness.AGENT_PROFILE : AgentFreshness.PLUGIN_MIXIN_PROFILE;
		Path workspace = AgentFreshness.detectWorkspaceRoot();
		out("judge.profile", profileName);
		out("judge.product", product);
		out("judge.workspace", workspace);
		AgentFreshness.StampVerdict verdict;
		try {
			verdict = AgentFreshness.inspect(profile, product, workspace);
		} catch (Throwable t) {
			out("judge.verdict", "INCONCLUSIVE");
			out("judge.reason", "the judgement threw: " + t);
			return;
		}
		out("judge.verdict", verdict.verdict);
		out("judge.reason", verdict.reason);
		verdict.readings.forEach((key, value) -> out("judge.reading." + key, value));
	}

	/**
	 * The production plugin judgement: locate the container the JVM really loaded the anchor from, then judge that
	 * container. Used by the rows that need an origin the classpath cannot fake (conflict / unnameable source).
	 */
	private static void judgePlugin() {
		Path workspace = AgentFreshness.detectWorkspaceRoot();
		out("judge.profile", "plugin-mixin-via-origin");
		out("judge.workspace", workspace);
		AgentFreshness.StampVerdict verdict;
		try {
			verdict = AgentFreshness.judgePlugin(workspace);
		} catch (Throwable t) {
			out("judge.verdict", "INCONCLUSIVE");
			out("judge.reason", "the judgement threw: " + t);
			return;
		}
		out("judge.verdict", verdict.verdict);
		out("judge.reason", verdict.reason);
		verdict.readings.forEach((key, value) -> out("judge.reading." + key, value));
	}

	/** Oracle: the stamp text exactly as it sits in the product. */
	private static void stamp(Path product) throws Exception {
		String text = readEntry(product, STAMP_ENTRY);
		out("stamp.present", text != null);
		if (text == null) return;
		String[] lines = text.split("\n");
		for (int i = 0; i < lines.length; i++) {
			if (!lines[i].isEmpty()) out("stamp.line." + i, lines[i]);
		}
		Map<String, String> fields = fields(text);
		out("stamp.field.stamp.form", fields.getOrDefault("stamp.form", "absent"));
		out("stamp.field.stamp.product.id", fields.getOrDefault("stamp.product.id", "absent"));
		out("stamp.field.stamp.product.entries.sha256", fields.getOrDefault("stamp.product.entries.sha256", "absent"));
		out("stamp.field.stamp.classes.count", fields.getOrDefault("stamp.classes.count", "absent"));
		out("stamp.field.stamp.built.at", fields.getOrDefault("stamp.built.at", "absent"));
	}

	/** Oracle: independent re-enumeration of the product's entries and of the canonical digest. */
	private static void entries(Path product) throws Exception {
		Map<String, String> entries = enumerate(product);
		out("entries.count", entries.size());
		out("entries.class.count", entries.keySet().stream().filter(n -> n.endsWith(".class")).count());
		out("entries.digest", digest(entries));
		out("entries.has.manifest", entries.containsKey(MANIFEST_ENTRY));
	}

	/** Oracle: sha256 of one entry's bytes as they sit in the product. */
	private static void entrySha(Path product, String entry) throws Exception {
		byte[] bytes = readEntryBytes(product, entry);
		out("entry.name", entry);
		out("entry.sha256", bytes == null ? "missing" : sha256(bytes));
	}

	/** Oracle + judgement for the product this JVM really loaded: three independent statements of one identity. */
	private static void locate() {
		Class<?> anchor;
		try {
			anchor = Class.forName("remold.mixin.MixinHotSwap", false, PluginStampProbe.class.getClassLoader());
		} catch (Throwable t) {
			out("locate.anchor", "not loaded: " + t.getClass().getSimpleName());
			out("locate.verdict", "INCONCLUSIVE");
			return;
		}
		String codeSource = "none";
		try {
			java.security.CodeSource cs = anchor.getProtectionDomain().getCodeSource();
			if (cs != null && cs.getLocation() != null) codeSource = cs.getLocation().toString();
		} catch (Throwable ignored) {
			codeSource = "unreadable";
		}
		out("locate.codeSource", codeSource);
		String resource = "none";
		try {
			java.net.URL url = anchor.getResource("/remold/mixin/MixinHotSwap.class");
			if (url != null) resource = url.toString();
		} catch (Throwable ignored) {
			resource = "unreadable";
		}
		out("locate.resourceUrl", resource);
		AgentFreshness.Resolution resolution = AgentFreshness.resolvePluginOrigin();
		out("locate.origin", resolution.origin == null ? "unknown" : resolution.origin.toString());
		out("locate.origin.via", resolution.via);
		out("locate.origin.detail", resolution.detail);
		AgentFreshness.StampVerdict verdict = AgentFreshness.judgePlugin(AgentFreshness.detectWorkspaceRoot());
		out("locate.verdict", verdict.verdict);
		out("locate.reason", verdict.reason);
		out("locate.artifact.class.entry.sha256", verdict.readings.getOrDefault("artifact.class.entry.sha256", "absent"));
		verdict.readings.forEach((key, value) -> out("locate.reading." + key, value));
	}

	// ---------------------------------------------------------------------------------------------

	/** Entry name -> sha256 of its decompressed content, minus the stamp (and the manifest, see the judge). */
	private static Map<String, String> enumerate(Path product) throws Exception {
		Map<String, String> entries = new TreeMap<>();
		if (Files.isRegularFile(product)) {
			try (ZipFile zip = new ZipFile(product.toFile())) {
				for (ZipEntry entry : Collections.list(zip.entries())) {
					if (entry.isDirectory()) continue;
					if (entry.getName().equals(STAMP_ENTRY)) continue;
					if (entry.getName().equals(MANIFEST_ENTRY)) continue;
					try (InputStream in = zip.getInputStream(entry)) {
						entries.put(entry.getName(), sha256(in.readAllBytes()));
					}
				}
			}
		} else if (Files.isDirectory(product)) {
			List<Path> files = new ArrayList<>();
			try (var walk = Files.walk(product)) {
				walk.filter(Files::isRegularFile).forEach(files::add);
			}
			for (Path file : files) {
				String relative = product.relativize(file).toString().replace('\\', '/');
				if (relative.equals(STAMP_ENTRY)) continue;
				entries.put(relative, sha256(Files.readAllBytes(file)));
			}
		}
		return entries;
	}

	/** The canonical digest: sorted `path NUL sha LF`, then sha256. Same rule for jar and directory. */
	private static String digest(Map<String, String> entries) throws Exception {
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, String> entry : entries.entrySet()) {
			sb.append(entry.getKey()).append('\0').append(entry.getValue()).append('\n');
		}
		return sha256(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	private static String readEntry(Path product, String entry) throws Exception {
		byte[] bytes = readEntryBytes(product, entry);
		return bytes == null ? null : new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
	}

	private static byte[] readEntryBytes(Path product, String entry) throws Exception {
		if (Files.isRegularFile(product)) {
			try (ZipFile zip = new ZipFile(product.toFile())) {
				ZipEntry found = zip.getEntry(entry);
				if (found == null) return null;
				try (InputStream in = zip.getInputStream(found)) {
					return in.readAllBytes();
				}
			}
		}
		Path file = product.resolve(entry);
		return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
	}

	private static Map<String, String> fields(String stampText) {
		Map<String, String> fields = new LinkedHashMap<>();
		for (String line : stampText.split("\n")) {
			int eq = line.indexOf('=');
			if (eq > 0) fields.put(line.substring(0, eq), line.substring(eq + 1));
		}
		return fields;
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
