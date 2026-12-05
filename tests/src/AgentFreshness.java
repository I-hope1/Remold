import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 探针的**公共前置断言**：证明"这一轮跑的到底是哪一份产物、它是不是本工作区刚构建出来的东西"。
 *
 * <p>为什么必须集中在一处：这条断言的意义是"探针读到的是我这一轮改的代码"。它一旦缺失，产出的每个"绿"都可能是
 * 上一版代码的读数——本仓库已经为此付过代价（变异不转红被误判成"断言不承载因果"，实际是工作区切了分支）。
 * 逐个探针各加一份必然会有漏项，所以只留这一个入口，所有 JBR 探针在 {@code main} 开头调用它。</p>
 *
 * <p><b>判定对象是"JVM 实际加载的那个产物"，判据是产物自带的 build stamp</b>（`docs/status.md` 风险 39）。
 * 产物由 {@link #locateProduct()} 定位：首选 {@code RemoldAgent.class} 的 {@code CodeSource}；本仓库的 agent
 * 类由 bootstrap loader 定义（见 {@code AgentBootstrap} 的 javadoc），此时 {@code CodeSource} 为空，于是退到
 * JVM 启动参数里的 {@code -javaagent:} 条目——那是运行期事实，不是构建目录里猜出来的路径。两处都取不到或候选
 * 不唯一 → {@link Verdict#INCONCLUSIVE}，<b>不算通过</b>。</p>
 *
 * <p>为什么不再用 raw 字节或规范文本直接比对：</p>
 * <ul>
 *   <li>发行 jar 由 shadowJar 把 {@code org.objectweb.asm} 重定位成 {@code remold.internal.asm}，raw 字节
 *       必然不同（假红）；</li>
 *   <li>规范文本（类名/签名/常量）对 relocation 免疫，但**不含指令流**，纯方法体改动看不见——已实测：
 *       往 {@code transformNow} 头部插一条 {@code NOP}，raw 变了而规范摘要不变（`docs/adversarial/08` §3/§6）；</li>
 *   <li>两侧产物都由同一份**未重建**的旧源码构建时，任何"产物 vs 产物"的比较都照样绿。</li>
 * </ul>
 *
 * <p>因此判据换成构建期写入的 stamp（{@code META-INF/remold-build-stamp}）：git SHA / dirty 标志 / **源码指纹**
 * （{@code api/src}+{@code core/src} 全部文件的内容哈希）/ 每个参与类的 **pre**（构建输出字节）与 **post**
 * （jar 内重定位后字节）sha256。三条互相独立的轴：</p>
 * <ol>
 *   <li>{@code product}：产物自带字节 vs stamp 记录的该形态哈希；</li>
 *   <li>{@code build-output}：stamp 记录的 pre 哈希 vs 当前 {@code core/build/classes/java/main} 字节；</li>
 *   <li>{@code sources}：stamp 记录的源码指纹 vs 当前工作区源码指纹。</li>
 * </ol>
 * <p>任一轴不符即 {@link Verdict#STALE}（并在 {@link StampVerdict#reason} 里点名是哪条轴）；stamp 缺失/不可解析/
 * 与产物形态不符/取不到权威侧（构建输出或源码指纹）→ {@link Verdict#INCONCLUSIVE}。两条都**不是通过**。</p>
 *
 * <p>规范文本比对保留为**诊断读数**（{@link #canonicalVerdict}），不参与判定：它恰恰看不见方法体，所以"stamp 红、
 * canonical 绿"的对照正是"红是 stamp 判出来的、不是被 canonical 先拒"的证据（`docs/adversarial/08` §4）。</p>
 */
public final class AgentFreshness {

	private AgentFreshness() { }

	/** 判定三分：一致 / 陈旧 / 无法确认。<b>无法确认不算通过</b>，调用方必须把它与"陈旧"区分开来报。 */
	public enum Verdict {
		/** 实际加载的产物自带 stamp，且三条轴都与当前工作区一致。 */
		FRESH,
		/** 产物与本工作区的构建/源码不一致——真的陈旧、被替换或被改写。 */
		STALE,
		/** 定位不到产物、读不到 stamp、或取不到权威侧：不构成"通过"。 */
		INCONCLUSIVE;

		public boolean isFresh() {
			return this == FRESH;
		}
	}

	/** 构建期写入产物的 stamp 条目（`core/build.gradle`）。目录形态的产物写在同一相对路径下。 */
	public static final String STAMP_ENTRY = "META-INF/remold-build-stamp";

	/** stamp 覆盖的 agent 类；`core/build.gradle` 的 `buildStampClasses` 必须与之一致。 */
	public static final String[] STAMP_CLASSES = {
		"remold/RemoldAgent.class",
		"remold/ref/InitFix.class",
	};

	/** 规范文本诊断覆盖的 agent 类（比 stamp 多一个，历史覆盖面保持不缩）。 */
	private static final String[] CANONICAL_CLASSES = {
		"remold/RemoldAgent.class",
		"remold/ref/InitFix.class",
		"remold/ClassDiffUtil.class",
	};

	/** shadowJar 把 ASM 重定位成内部包；规范文本归一化时把两侧都还原成原始名。 */
	private static final String[] RELOCATED_PREFIXES = {
		"remold/internal/asm", "remold.internal.asm",
	};

	/**
	 * What a product's stamp is expected to say, and where its authoritative side lives.
	 *
	 * <p>Every value that used to be a constant here is a field: the stamped classes, the source roots whose
	 * fingerprint is authoritative, the build files that can change the bytes, and the products a carrier needs
	 * before it may claim anything. Keeping them in a profile is what lets one implementation judge two products
	 * instead of a second judge appearing next to this one.</p>
	 */
	public static final class ProductProfile {

		/** The value {@code stamp.product.id} must carry; a stamp that omits it cannot be attributed. */
		public final String productId;
		/** Relative entry (jar) or file (directory) that holds the stamp. */
		public final String stampEntry;
		/** Stamped class resources, relative to the product root. */
		public final String[] stampClasses;
		/** Source roots, relative to the workspace root, whose contents the fingerprint covers. */
		public final String[] sourceRoots;
		/** Build files whose edits can change the product's bytes. */
		public final String[] buildFiles;
		/** Products that must be judged before a carrier may report a pass; empty means "this product alone". */
		public final String[] requiredProducts;
		/**
		 * Where this workspace's build output for the product lives, relative to the workspace root. The {@code pre}
		 * hashes are the compiled bytes, so this is what the build-output axis compares against; using the agent's
		 * directory for the plugin made every plugin judge {@code INCONCLUSIVE(build-output-missing)}.
		 */
		public final String buildOutputRoot;

		public ProductProfile(String productId, String stampEntry, String[] stampClasses, String[] sourceRoots,
		                      String[] buildFiles, String[] requiredProducts) {
			this(productId, stampEntry, stampClasses, sourceRoots, buildFiles, requiredProducts,
				"core/build/classes/java/main");
		}

		public ProductProfile(String productId, String stampEntry, String[] stampClasses, String[] sourceRoots,
		                      String[] buildFiles, String[] requiredProducts, String buildOutputRoot) {
			this.productId = productId;
			this.stampEntry = stampEntry;
			this.stampClasses = stampClasses.clone();
			this.sourceRoots = sourceRoots.clone();
			this.buildFiles = buildFiles.clone();
			this.requiredProducts = requiredProducts.clone();
			this.buildOutputRoot = buildOutputRoot;
		}

		/** The same profile with a different stamped-class set (the stamp itself declares which classes it covers). */
		ProductProfile withClasses(String[] classes) {
			return new ProductProfile(productId, stampEntry, classes, sourceRoots, buildFiles, requiredProducts,
				buildOutputRoot);
		}

		/** Whether a carrier that needs {@code productId} has to judge this product at all. */
		public boolean shouldCheck(String wantedProductId) {
			for (String required : requiredProducts) {
				if (required.equals(wantedProductId)) return true;
			}
			return productId.equals(wantedProductId);
		}
	}

	/**
	 * The product ids written into the stamps by the build scripts. They must match
	 * {@code rootProject.ext.remoldProductIds} in {@code core/build.gradle} exactly: a mismatch would make the
	 * judge call a product of this very build "stale", which looks exactly like an out-of-date artifact.
	 */
	/** The archive manifest; never part of an entries digest (see {@link #productEntriesDigest(Path, String)}). */
	public static final String MANIFEST_ENTRY = "META-INF/MANIFEST.MF";

	public static final String AGENT_PRODUCT_ID = "agent";
	public static final String PLUGIN_PRODUCT_ID = "plugin-mixin";

	/**
	 * Which products each carrier must judge before it may report anything.
	 *
	 * <p>An explicit table rather than a default: "check everything" would make a carrier red on machines that have
	 * no plugin at all, and "check only the agent" would silently drop the product whose bytes the carrier exists to
	 * exercise. A carrier that is not listed is an error, not a guess.</p>
	 */
	public static final Map<String, String[]> REQUIRED_PRODUCTS = Map.of(
		"mixin-capture", new String[] { AGENT_PRODUCT_ID, PLUGIN_PRODUCT_ID },
		"mx-x02", new String[] { AGENT_PRODUCT_ID, PLUGIN_PRODUCT_ID },
		"mx-inv-3", new String[] { AGENT_PRODUCT_ID, PLUGIN_PRODUCT_ID },
		"agent-freshness", new String[] { AGENT_PRODUCT_ID },
		"pending-lifecycle", new String[] { AGENT_PRODUCT_ID },
		"r42-reader-coverage", new String[] { AGENT_PRODUCT_ID });

	/** The products a carrier needs; throws for an unknown carrier instead of inventing a default. */
	public static String[] requiredProducts(String carrierId) {
		String[] required = REQUIRED_PRODUCTS.get(carrierId);
		if (required == null) {
			throw new IllegalArgumentException("unknown carrier '" + carrierId + "'; known carriers: "
				+ new java.util.TreeSet<>(REQUIRED_PRODUCTS.keySet()));
		}
		return required.clone();
	}

	/** Where a loaded product came from, and whether that answer is unique. */
	public static final class Resolution {

		/** The container (jar file or directory) the anchor class was defined from; {@code null} when unknown. */
		public final Path origin;
		/** {@code code-source} / {@code resource} / {@code both} / {@code ambiguous} / {@code none}. */
		public final String via;
		/** Human-readable reason, used as the verdict reason when the origin is not unique. */
		public final String detail;

		Resolution(Path origin, String via, String detail) {
			this.origin = origin;
			this.via = via;
			this.detail = detail;
		}
	}

	/**
	 * Turn a location URI into the container path a product lives in.
	 *
	 * <p>Handles {@code file:} (which may name a jar file <em>or</em> a directory) and {@code jar:} (whose scheme
	 * part is the container plus an entry; passing it straight to {@link Path#of(URI)} throws
	 * {@code FileSystemNotFoundException}, so the container is split out first). Anything else resolves to
	 * {@code null} rather than to a guess.</p>
	 */
	public static Path resolveContainer(java.net.URI location) {
		if (location == null || location.getScheme() == null) return null;
		String scheme = location.getScheme();
		try {
			if ("file".equals(scheme)) {
				return Path.of(location);
			}
			if ("jar".equals(scheme)) {
				String specific = location.getSchemeSpecificPart();
				int bang = specific.indexOf("!/");
				String container = bang < 0 ? specific : specific.substring(0, bang);
				return Path.of(java.net.URI.create(container));
			}
		} catch (Throwable ignored) {
			return null;
		}
		return null;
	}

	/** Convenience for URLs: a resource URL of the plugin's anchor class. */
	public static Path resolveContainer(java.net.URL url) {
		if (url == null) return null;
		try {
			if ("jar".equals(url.getProtocol())) {
				java.net.URLConnection connection = url.openConnection();
				if (connection instanceof java.net.JarURLConnection jarConnection) {
					return Path.of(jarConnection.getJarFileURL().toURI());
				}
				return resolveContainer(url.toURI());
			}
			return resolveContainer(url.toURI());
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** The class whose resource URL names the plugin product. */
	public static final String PLUGIN_ANCHOR = "remold/mixin/MixinHotSwap.class";

	/**
	 * The container a class resource lives in.
	 *
	 * <p>{@link #resolveContainer(java.net.URI)} answers this for {@code jar:} URLs, but a class loaded from a
	 * <em>directory</em> has a plain {@code file:} resource URL that names the class file itself. Feeding that to the
	 * generic resolver yields the class file, which then never equals the {@code CodeSource} directory and makes every
	 * directory-form plugin look "ambiguous". So the entry suffix is stripped here: the container is the directory that
	 * holds the first path segment of the entry.</p>
	 */
	public static Path resolveResourceContainer(java.net.URL resource, String entry) {
		if (resource == null) return null;
		try {
			if ("jar".equals(resource.getProtocol())) return resolveContainer(resource.toURI());
			if (!"file".equals(resource.getProtocol())) return resolveContainer(resource.toURI());
			Path path = Path.of(resource.toURI());
			Path candidate = path;
			// Walk the parents from the file outwards, so the segments are consumed last-first.
			List<String> segments = new ArrayList<>(java.util.Arrays.asList(entry.split("/")));
			Collections.reverse(segments);
			for (String segment : segments) {
				if (candidate == null || candidate.getFileName() == null
					|| !candidate.getFileName().toString().equals(segment)) {
					candidate = null;
					break;
				}
				candidate = candidate.getParent();
			}
			if (candidate != null) return candidate;
			return resolveContainer(resource.toURI());
		} catch (Throwable ignored) {
			return null;
		}
	}

	/**
	 * Locate the plugin product from the class the carrier actually uses.
	 *
	 * <p>The anchor class is looked up by name because the plugin is a {@code compileOnly} dependency: this module
	 * must compile without it.</p>
	 *
	 * <p>Two sources are consulted - the {@code CodeSource} of the loaded class and the URL of its own class
	 * resource - but their agreement is <em>not</em> the evidence: on most deployments both name the same container,
	 * so a cross-check between them is one fact written twice. What matters is whether there is exactly one
	 * container position; when two positions appear, the class may have been loaded from a copy nobody intends to
	 * judge, and then the honest answer is "unknown" rather than "pick one".</p>
	 */
	public static Resolution resolvePluginOrigin() {
		Class<?> anchor;
		try {
			anchor = Class.forName("remold.mixin.MixinHotSwap", false, AgentFreshness.class.getClassLoader());
		} catch (Throwable t) {
			return new Resolution(null, "none", "anchor class not loaded: " + t.getClass().getSimpleName());
		}
		Path fromCodeSource = null;
		try {
			java.security.CodeSource codeSource = anchor.getProtectionDomain().getCodeSource();
			if (codeSource != null && codeSource.getLocation() != null) {
				fromCodeSource = resolveContainer(codeSource.getLocation().toURI());
			}
		} catch (Throwable ignored) {
			fromCodeSource = null;
		}
		Path fromResource = null;
		try {
			java.net.URL resource = anchor.getResource("/" + PLUGIN_ANCHOR);
			fromResource = resolveResourceContainer(resource, PLUGIN_ANCHOR);
		} catch (Throwable ignored) {
			fromResource = null;
		}
		if (fromCodeSource == null && fromResource == null) {
			return new Resolution(null, "none", "neither the CodeSource nor the class resource names a container");
		}
		if (fromCodeSource != null && fromResource != null) {
			Path a = normalize(fromCodeSource);
			Path b = normalize(fromResource);
			if (a.equals(b)) return new Resolution(a, "both", "one container named by both sources");
			return new Resolution(null, "ambiguous", "two containers: code-source=" + a + " resource=" + b);
		}
		return new Resolution(null, "ambiguous", "only one source resolved ("
			+ (fromCodeSource != null ? "code-source" : "resource") + "); a single source cannot rule out a copy");
	}

	private static Path normalize(Path path) {
		try {
			return path.toAbsolutePath().normalize();
		} catch (Throwable t) {
			return path;
		}
	}

	/**
	 * Diagnose where a plugin could have been loaded from, without letting that influence the verdict.
	 *
	 * <p>{@code -Dremold.plugin.jars} says what the host intended, which is not necessarily what the JVM loaded, so
	 * it is recorded and never trusted. The classpath scan lists entries that carry the plugin's package, which is
	 * what explains "why was a different copy loaded" after the fact.</p>
	 */
	public static void diagnosticPluginSources(Map<String, String> readings) {
		if (readings == null) return;
		String declared = System.getProperty("remold.plugin.jars");
		readings.put("diagnostic.dremold.plugin.jars", declared == null || declared.isEmpty() ? "unset" : declared);
		List<String> onClasspath = new ArrayList<>();
		for (String entry : String.valueOf(System.getProperty("java.class.path", "")).split(java.io.File.pathSeparator)) {
			if (entry.isEmpty()) continue;
			try {
				Path path = Path.of(entry);
				if (Files.isRegularFile(path) && entry.contains("plugin")) onClasspath.add(entry);
				else if (Files.isDirectory(path) && Files.isDirectory(path.resolve("remold/mixin"))) onClasspath.add(entry);
			} catch (Throwable ignored) {
				// an unreadable classpath entry is not a diagnostic
			}
		}
		readings.put("diagnostic.classpath.plugin.entries", onClasspath.isEmpty() ? "none" : String.join(",", onClasspath));
	}

	/** Reads a product's stamp entry from the container, jar or directory. */
	public static String readStampFrom(Path origin, String stampEntry) {
		if (origin == null) return null;
		try {
			if (Files.isRegularFile(origin)) {
				try (ZipFile zip = new ZipFile(origin.toFile())) {
					ZipEntry entry = zip.getEntry(stampEntry);
					if (entry == null) return null;
					try (InputStream in = zip.getInputStream(entry)) {
						return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
					}
				}
			}
			Path file = origin.resolve(stampEntry);
			return Files.isRegularFile(file)
				? new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8)
				: null;
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** The agent jar: same class list and source roots this file has always used. */
	public static final ProductProfile AGENT_PROFILE = new ProductProfile(
		AGENT_PRODUCT_ID,
		STAMP_ENTRY,
		STAMP_CLASSES,
		new String[] { "api/src", "core/src" },
		// `core/build.gradle` is deliberately absent: the agent stamp's fingerprint covers the two source roots
		// only (`stampSourceFingerprint` in core/build.gradle), and a build-file edit still changes the jar's bytes,
		// which the product axis catches.
		new String[0],
		new String[] { AGENT_PRODUCT_ID });

	/**
	 * The Mixin plugin jar (and its classes directory form). Its class list is passed in by the carrier because the
	 * product is enumerated there; the anchor class is the one a carrier actually loads.
	 */
	public static final ProductProfile PLUGIN_MIXIN_PROFILE = new ProductProfile(
		PLUGIN_PRODUCT_ID,
		STAMP_ENTRY,
		new String[] { "remold/mixin/MixinHotSwap.class" },
		new String[] { "plugin-mixin/src" },
		// Same coverage as `stampSourceFiles` in plugin-mixin/build.gradle: the module's build file and the
		// settings file that decides which modules exist at all.
		new String[] { "plugin-mixin/build.gradle", "settings.gradle" },
		new String[] { AGENT_PRODUCT_ID, PLUGIN_PRODUCT_ID },
		"plugin-mixin/build/classes/java/main");

	/** 判定读数：哪条轴命中了、每条轴各自看到什么。 */
	public static final class StampVerdict {

		public final Verdict verdict;
		/** 命中的轴（逗号分隔，按 `product` → `build-output` → `sources` 顺序），或 {@code match}。 */
		public final String reason;
		/** 逐项读数，键名自带归属（`stamp.*` / `product.*` / `build.*` / `workspace.*`）。 */
		public final Map<String, String> readings;

		StampVerdict(Verdict verdict, String reason, Map<String, String> readings) {
			this.verdict = verdict;
			this.reason = reason;
			this.readings = Collections.unmodifiableMap(new LinkedHashMap<>(readings));
		}
	}

	/** 产物定位结果：`product` 为 {@code null} 表示定位不到，`via` 说明用了哪条运行期事实。 */
	public static final class Located {

		public final Path product;
		/** {@code code-source} / {@code javaagent} / {@code none} / {@code ambiguous}。 */
		public final String via;

		Located(Path product, String via) {
			this.product = product;
			this.via = via;
		}
	}

	/**
	 * 校验并汇报。
	 *
	 * @param check 断言出口：{@code (ok, message)}
	 * @param note  信息出口：{@code (message)}
	 * @return 判定为 {@link Verdict#FRESH} 时返回 {@code true}
	 */
	public static boolean verify(BiConsumer<Boolean, String> check, Consumer<String> note) {
		return verify(check, note, "freshness").isFresh();
	}

	/**
	 * 三分版：返回 {@link Verdict}，{@code label} 只用于消息前缀。
	 *
	 * <p>判定只由产物自带的 stamp 决定（见类 javadoc 的三条轴）；规范文本比对只打印成诊断读数。</p>
	 */
	public static Verdict verify(BiConsumer<Boolean, String> check, Consumer<String> note, String label) {
		note.accept(label + ": workspace " + gitState());
		Located located = locateProduct();
		note.accept(label + ": loaded product " + describeLocated(located));
		Path workspace = detectWorkspaceRoot();
		StampVerdict stamp = inspect(located.product, workspace);
		for (Map.Entry<String, String> entry : stamp.readings.entrySet()) {
			note.accept(label + ": readout " + entry.getKey() + " = " + entry.getValue());
		}
		Verdict canonical = canonicalVerdict(located.product, workspace);
		note.accept(label + ": stamp=" + stamp.verdict + " (reason=" + stamp.reason + ") canonical=" + canonical);
		switch (stamp.verdict) {
			case FRESH -> check.accept(true, label + ": the product this JVM loaded ("
				+ describeProduct(located.product) + ", via " + located.via
				+ ") carries a build stamp that matches this workspace's build output and sources");
			case STALE -> check.accept(false, label + ": STALE - the product this JVM loaded ("
				+ describeProduct(located.product) + ", via " + located.via + ") does not match this workspace"
				+ " (failing axis: " + stamp.reason + "); the probe is running different code than this"
				+ " workspace built");
			default -> check.accept(false, label + ": INCONCLUSIVE - " + stamp.reason
				+ ": the product this JVM loaded could not be identified or compared; this is not a pass");
		}
		return stamp.verdict;
	}

	// -----------------------------------------------------------------------------------------
	// 产物定位
	// -----------------------------------------------------------------------------------------

	/**
	 * 定位"JVM 实际加载的产物"。
	 *
	 * <p>首选 {@code CodeSource}：它由定义该类的加载器给出，是最直接的一手事实。为 {@code null} 时（本仓库
	 * {@code AgentBootstrap} 把 agent JAR 追加到 bootstrap 搜索路径并用 bootstrap loader 加载
	 * {@link remold.RemoldAgent}，bootstrap 定义的类没有 CodeSource），退到 JVM 启动参数里的
	 * {@code -javaagent:} 条目——这是运行期事实，且有唯一性要求：恰好一个候选 JAR 里含
	 * {@code remold/RemoldAgent.class} 才算数，否则 {@code ambiguous}。</p>
	 */
	public static Located locateProduct() {
		try {
			java.security.CodeSource codeSource = remold.RemoldAgent.class.getProtectionDomain().getCodeSource();
			if (codeSource != null && codeSource.getLocation() != null) {
				return new Located(Paths.get(codeSource.getLocation().toURI()), "code-source");
			}
		} catch (Throwable ignored) {
			// fall through to the runtime argument below
		}
		List<Path> agents = new ArrayList<>();
		try {
			for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
				Path agent = parseJavaAgent(argument);
				if (agent != null) agents.add(agent);
			}
		} catch (Throwable ignored) {
			return new Located(null, "none");
		}
		if (agents.isEmpty()) return new Located(null, "none");
		if (agents.size() > 1) return new Located(null, "ambiguous");
		return new Located(agents.get(0), "javaagent");
	}

	/** {@code -javaagent:<jar>[=<args>]} → jar 路径；不是 agent 参数、或该 jar 里没有 agent 类时返回 {@code null}。 */
	private static Path parseJavaAgent(String argument) {
		if (argument == null || !argument.startsWith("-javaagent:")) return null;
		String value = argument.substring("-javaagent:".length());
		int equals = value.indexOf('=');
		if (equals >= 0) value = value.substring(0, equals);
		if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
			value = value.substring(1, value.length() - 1);
		}
		try {
			Path candidate = Paths.get(value);
			if (!Files.isRegularFile(candidate)) return null;
			try (ZipFile zip = new ZipFile(candidate.toFile())) {
				if (zip.getEntry("remold/RemoldAgent.class") == null) return null;
			}
			return candidate;
		} catch (Throwable ignored) {
			return null;
		}
	}

	/** {@code RemoldAgent.class} 实际来自哪个产物（{@code null} = 定位不到）。保留旧入口。 */
	public static Path loadedProduct() {
		return locateProduct().product;
	}

	// -----------------------------------------------------------------------------------------
	// stamp 判定（纯函数：产物字节 / stamp 文本 / 当前构建输出 / 当前源码指纹）
	// -----------------------------------------------------------------------------------------

	/** 解析 stamp 文本；schema 不是 1 或文本为空时返回 {@code null}。 */
	public static Map<String, String> parseStamp(String stampText) {
		if (stampText == null || stampText.isEmpty()) return null;
		Map<String, String> fields = new LinkedHashMap<>();
		for (String line : stampText.split("\n")) {
			if (line.isEmpty()) continue;
			int equals = line.indexOf('=');
			if (equals <= 0) continue;
			fields.put(line.substring(0, equals), line.substring(equals + 1));
		}
		if (!"1".equals(fields.get("stamp.schema"))) return null;
		return fields;
	}

	/**
	 * 纯函数判定：给定产物形态、产物内读出的类字节、stamp 文本、当前构建输出字节与当前源码指纹，给出三分判定。
	 *
	 * @param jarProduct        产物是 jar（真）还是解包目录（假）
	 * @param productClasses    从产物自身读出的类字节（键为 {@link #STAMP_CLASSES} 的相对路径）
	 * @param buildOutputClasses 当前 {@code core/build/classes/java/main} 下同名类的字节
	 * @param workspaceFingerprint {@link #sourceFingerprint(Path)} 的结果，{@code null}/`unavailable` 表示取不到
	 */
	public static StampVerdict judgeStamp(String stampText, boolean jarProduct,
	                                      Map<String, byte[]> productClasses, Map<String, byte[]> buildOutputClasses,
	                                      String workspaceFingerprint) {
		return judgeStamp(AGENT_PROFILE, stampText, jarProduct, productClasses, buildOutputClasses,
			workspaceFingerprint, null);
	}

	/**
	 * Profile-aware judgement. The old signature delegates here with {@link #AGENT_PROFILE}, so existing callers keep
	 * their behaviour; what the profile adds is the product identity, the manifest scope and the stamped class list.
	 *
	 * @param profile            the product's expectations
	 * @param sourcesManifest    the manifest this workspace would produce, or {@code null} when it cannot be built
	 * @param verifiesProductId  whether a missing {@code stamp.product.id} should be refused (see {@link #PLUGIN_MIXIN_PROFILE})
	 */
	public static StampVerdict judgeStamp(ProductProfile profile, String stampText, boolean jarProduct,
	                                      Map<String, byte[]> productClasses, Map<String, byte[]> buildOutputClasses,
	                                      String workspaceFingerprint) {
		return judgeStamp(profile, stampText, jarProduct, productClasses, buildOutputClasses, workspaceFingerprint,
			null);
	}

	public static StampVerdict judgeStamp(ProductProfile profile, String stampText, boolean jarProduct,
	                                      Map<String, byte[]> productClasses, Map<String, byte[]> buildOutputClasses,
	                                      String workspaceFingerprint, String sourcesManifest) {
		return judgeStamp(profile, stampText, jarProduct, productClasses, buildOutputClasses, workspaceFingerprint,
			sourcesManifest, null);
	}

	public static StampVerdict judgeStamp(ProductProfile profile, String stampText, boolean jarProduct,
	                                      Map<String, byte[]> productClasses, Map<String, byte[]> buildOutputClasses,
	                                      String workspaceFingerprint, String sourcesManifest,
	                                      String productEntriesDigest) {
		Map<String, String> readings = new LinkedHashMap<>();
		readings.put("product.form", jarProduct ? "jar" : "directory");
		if (stampText == null) return new StampVerdict(Verdict.INCONCLUSIVE, "stamp-missing", readings);
		Map<String, String> fields = parseStamp(stampText);
		if (fields == null) return new StampVerdict(Verdict.INCONCLUSIVE, "stamp-unparsable", readings);
		copyIfPresent(fields, readings, "stamp.form");
		copyIfPresent(fields, readings, "stamp.git.sha");
		copyIfPresent(fields, readings, "stamp.git.short");
		copyIfPresent(fields, readings, "stamp.git.dirty");
		copyIfPresent(fields, readings, "stamp.built.at");
		copyIfPresent(fields, readings, "stamp.sources.fingerprint");
		readings.put("workspace.sources.fingerprint", String.valueOf(workspaceFingerprint));

		String expectedForm = jarProduct ? "jar" : "dir";
		if (!expectedForm.equals(fields.get("stamp.form"))) {
			// A stamp that describes a different kind of product cannot be compared with this one.
			return new StampVerdict(Verdict.INCONCLUSIVE, "stamp-form", readings);
		}

		// ---- axis: product identity ----
		// "no id" and "wrong id" are different findings and stay different: an absent id means the stamp cannot be
		// attributed to any product (nothing to compare, so INCONCLUSIVE), while a wrong id means we are holding
		// another product's provenance and comparing it would be comparing the wrong thing (STALE(product)).
		String declaredProductId = fields.get("stamp.product.id");
		readings.put("stamp.product.id", declaredProductId == null ? "absent" : declaredProductId);
		readings.put("profile.product.id", profile.productId);
		boolean productIdMissing = declaredProductId == null || declaredProductId.isEmpty();
		boolean productIdWrong = !productIdMissing && !profile.productId.equals(declaredProductId);

		Set<String> stale = new LinkedHashSet<>();
		Set<String> inconclusive = new LinkedHashSet<>();
		if (productIdMissing) inconclusive.add("product-id-missing");
		if (productIdWrong) stale.add("product");
		int compared = 0;
		for (String resource : profile.stampClasses) {
			String productKey = "stamp.class." + resource + (jarProduct ? ".post" : ".pre");
			String buildKey = "stamp.class." + resource + ".pre";
			String declaredProduct = fields.get(productKey);
			String declaredBuild = fields.get(buildKey);
			if (declaredProduct == null || declaredBuild == null) {
				inconclusive.add("stamp-incomplete");
				readings.put("stamp.class." + resource + ".expected", "missing");
				continue;
			}
			compared++;

			byte[] productBytes = productClasses == null ? null : productClasses.get(resource);
			if (productBytes == null) {
				stale.add("product");
				readings.put("product." + resource, "missing");
			} else {
				String actual = sha256(productBytes);
				readings.put("product." + resource, actual);
				// The bytes of this class *as they sit in the product*. It is not the bytes the JVM finally
				// defined: every ClassFileTransformer that touched the class sits between the two, so this
				// reading answers "which entry did we read", not "what is running".
				readings.put("artifact.class.entry.sha256." + resource, actual);
				readings.put("stamp.class." + resource + ".expected", declaredProduct);
				if (!declaredProduct.equals(actual)) stale.add("product");
			}

			byte[] builtBytes = buildOutputClasses == null ? null : buildOutputClasses.get(resource);
			if (builtBytes == null) {
				inconclusive.add("build-output-missing");
				readings.put("build." + resource, "missing");
			} else {
				String actual = sha256(builtBytes);
				readings.put("build." + resource, actual);
				if (!declaredBuild.equals(actual)) stale.add("build-output");
			}
		}

		int declaredCount = parseInt(fields.get("stamp.classes.count"));
		readings.put("stamp.classes.count", String.valueOf(declaredCount));
		readings.put("stamp.classes.compared", String.valueOf(compared));
		if (declaredCount < 0 || compared < declaredCount) inconclusive.add("stamp-count");

		// ---- axis: sources manifest ----
		// Absent is compatible (stamps written before the manifest existed stay judgeable by the fingerprint); present
		// but different means the two sides disagree about which files the fingerprint covers, which the fingerprint
		// itself cannot reveal.
		String declaredManifest = fields.get("stamp.sources.manifest");
		if (declaredManifest != null) {
			readings.put("stamp.sources.manifest", declaredManifest);
			if (sourcesManifest == null) {
				inconclusive.add("sources-manifest-unavailable");
			} else {
				readings.put("workspace.sources.manifest", sourcesManifest);
				if (!declaredManifest.equals(sourcesManifest)) stale.add("sources");
			}
		}

		// ---- axis: product entries ----
		// Absent is compatible for the same reason as the manifest, and it does not hand out a pass on the product
		// axis: the per-class comparison above still decides that axis. When present, the digest is recomputed from
		// the product's own entries, so a stamp that merely agrees with itself proves nothing.
		String declaredEntries = fields.get("stamp.product.entries.sha256");
		if (declaredEntries != null) {
			readings.put("stamp.product.entries.sha256", declaredEntries);
			String actualEntries = productEntriesDigest;
			if (actualEntries == null) {
				inconclusive.add("product-entries-unavailable");
			} else {
				readings.put("artifact.entries.sha256", actualEntries);
				if (!declaredEntries.equals(actualEntries)) stale.add("product");
			}
		}

		if (workspaceFingerprint == null || "unavailable".equals(workspaceFingerprint)) {
			inconclusive.add("sources-unavailable");
		} else if (!workspaceFingerprint.equals(fields.get("stamp.sources.fingerprint"))) {
			stale.add("sources");
		}

		if (!stale.isEmpty()) return new StampVerdict(Verdict.STALE, String.join(",", stale), readings);
		if (!inconclusive.isEmpty()) {
			return new StampVerdict(Verdict.INCONCLUSIVE, String.join(",", inconclusive), readings);
		}
		return new StampVerdict(Verdict.FRESH, "match", readings);
	}

	/**
	 * 读产物 + 读当前工作区的权威侧，然后 {@link #judgeStamp}。
	 *
	 * <p>产物字节只从**产物自身**取：jar 走 {@code ZipFile}，目录走同名相对路径；stamp 也从同一处读。构建输出与
	 * 源码指纹只作"本工作区此刻应该是什么"的权威侧，不用来替代产物读数。</p>
	 */
	public static StampVerdict inspect(Path product, Path workspaceRoot) {
		Map<String, String> prelude = new LinkedHashMap<>();
		prelude.put("product", product == null ? "unknown" : product.toString());
		if (product == null) return new StampVerdict(Verdict.INCONCLUSIVE, "product-unknown", prelude);
		String stampText;
		boolean jarProduct;
		Map<String, byte[]> productClasses = new LinkedHashMap<>();
		try {
			if (Files.isRegularFile(product)) {
				jarProduct = true;
				try (ZipFile zip = new ZipFile(product.toFile())) {
					ZipEntry stampEntry = zip.getEntry(STAMP_ENTRY);
					if (stampEntry == null) {
						stampText = null;
					} else {
						try (InputStream in = zip.getInputStream(stampEntry)) {
							stampText = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
						}
					}
					for (String resource : STAMP_CLASSES) {
						ZipEntry entry = zip.getEntry(resource);
						if (entry == null) continue;
						try (InputStream in = zip.getInputStream(entry)) {
							productClasses.put(resource, in.readAllBytes());
						}
					}
				}
			} else if (Files.isDirectory(product)) {
				jarProduct = false;
				Path stampFile = product.resolve(STAMP_ENTRY);
				stampText = Files.isRegularFile(stampFile)
					? new String(Files.readAllBytes(stampFile), java.nio.charset.StandardCharsets.UTF_8)
					: null;
				for (String resource : STAMP_CLASSES) {
					Path file = product.resolve(resource);
					if (Files.isRegularFile(file)) productClasses.put(resource, Files.readAllBytes(file));
				}
			} else {
				prelude.put("product.form", "unreadable");
				return new StampVerdict(Verdict.INCONCLUSIVE, "product-unreadable", prelude);
			}
		} catch (Throwable t) {
			prelude.put("product.error", t.toString());
			return new StampVerdict(Verdict.INCONCLUSIVE, "product-unreadable", prelude);
		}
		Map<String, byte[]> buildOutput = new LinkedHashMap<>();
		Path classesDir = workspaceRoot == null ? null : workspaceRoot.resolve("core/build/classes/java/main");
		for (String resource : STAMP_CLASSES) {
			if (classesDir == null) continue;
			Path file = classesDir.resolve(resource);
			try {
				if (Files.isRegularFile(file)) buildOutput.put(resource, Files.readAllBytes(file));
			} catch (Throwable ignored) {
				// absence is reported by the build-output axis
			}
		}
		StampVerdict judged = judgeStamp(stampText, jarProduct, productClasses, buildOutput,
			sourceFingerprint(workspaceRoot));
		Map<String, String> merged = new LinkedHashMap<>(prelude);
		merged.putAll(judged.readings);
		return new StampVerdict(judged.verdict, judged.reason, merged);
	}

	/**
	 * Profile-aware {@link #inspect(Path, Path)}: reads the profile's stamp entry and stamped classes, recomputes the
	 * product-entries digest and this workspace's manifest, and hands all of it to the judge.
	 */
	public static StampVerdict inspect(ProductProfile profile, Path product, Path workspaceRoot) {
		Map<String, String> prelude = new LinkedHashMap<>();
		prelude.put("product", product == null ? "unknown" : product.toString());
		prelude.put("profile.product.id", profile == null ? "unknown" : profile.productId);
		if (product == null || profile == null) {
			return new StampVerdict(Verdict.INCONCLUSIVE, "product-unknown", prelude);
		}
		String stampText;
		boolean jarProduct;
		Map<String, byte[]> productClasses = new LinkedHashMap<>();
		String[] resources = profile.stampClasses;
		try {
			if (Files.isRegularFile(product)) {
				jarProduct = true;
				try (ZipFile zip = new ZipFile(product.toFile())) {
					ZipEntry stampEntry = zip.getEntry(profile.stampEntry);
					if (stampEntry == null) {
						stampText = null;
					} else {
						try (InputStream in = zip.getInputStream(stampEntry)) {
							stampText = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
						}
					}
					resources = stampedClasses(profile, stampText);
					for (String resource : resources) {
						ZipEntry entry = zip.getEntry(resource);
						if (entry == null) continue;
						try (InputStream in = zip.getInputStream(entry)) {
							productClasses.put(resource, in.readAllBytes());
						}
					}
				}
			} else if (Files.isDirectory(product)) {
				jarProduct = false;
				Path stampFile = product.resolve(profile.stampEntry);
				stampText = Files.isRegularFile(stampFile)
					? new String(Files.readAllBytes(stampFile), java.nio.charset.StandardCharsets.UTF_8)
					: null;
				resources = stampedClasses(profile, stampText);
				for (String resource : resources) {
					Path file = product.resolve(resource);
					if (Files.isRegularFile(file)) productClasses.put(resource, Files.readAllBytes(file));
				}
			} else {
				prelude.put("product.form", "unreadable");
				return new StampVerdict(Verdict.INCONCLUSIVE, "product-unreadable", prelude);
			}
		} catch (Throwable t) {
			prelude.put("product.error", t.toString());
			return new StampVerdict(Verdict.INCONCLUSIVE, "product-unreadable", prelude);
		}
		Map<String, byte[]> buildOutput = new LinkedHashMap<>();
		for (String resource : resources) {
			if (workspaceRoot == null) continue;
			Path file = workspaceRoot.resolve(profile.buildOutputRoot).resolve(resource);
			try {
				if (Files.isRegularFile(file)) buildOutput.put(resource, Files.readAllBytes(file));
			} catch (Throwable ignored) {
				// absence is reported by the build-output axis
			}
		}
		StampVerdict judged = judgeStamp(profile.withClasses(resources), stampText, jarProduct, productClasses,
			buildOutput,
			sourceFingerprint(profile, workspaceRoot), sourcesManifest(profile, workspaceRoot),
			productEntriesDigest(product, profile.stampEntry));
		Map<String, String> merged = new LinkedHashMap<>(prelude);
		merged.putAll(judged.readings);
		return new StampVerdict(judged.verdict, judged.reason, merged);
	}

	/**
	 * 源码指纹：{@code api/src} 与 {@code core/src} 下**每个文件**（不只是 {@code .java}）的
	 * {@code 相对路径 NUL 内容 sha256 LF}，按条目字符串排序后整体取 sha256。
	 *
	 * <p>与 `core/build.gradle` 的 `stampSourceFingerprint` 必须逐字节一致（两侧都按条目字符串排序、都用小写
	 * 64 位十六进制）。取不到（{@code workspaceRoot == null} 或读取失败）返回 {@code "unavailable"}，判据据此
	 * 判 {@code INCONCLUSIVE}——不能因为读不到源码就放过。</p>
	 */
	public static String sourceFingerprint(Path workspaceRoot) {
		return sourceFingerprint(AGENT_PROFILE, workspaceRoot);
	}

	/**
	 * Profile-aware source fingerprint: every file under the profile's source roots plus the profile's build files,
	 * as {@code relative path NUL content sha256 LF}, sorted by that whole string, hashed once.
	 *
	 * <p>This must reproduce the producer's rule byte for byte - {@code stampSourceFingerprint} in
	 * {@code core/build.gradle} and {@code stampSourcesFingerprint} in {@code plugin-mixin/build.gradle} - including
	 * which files are covered: the agent stamp covers {@code api/src + core/src} only, the plugin stamp covers
	 * {@code plugin-mixin/src} plus its build file and {@code settings.gradle}. Recomputing the agent roots for a
	 * plugin product made every freshly built plugin judge STALE(sources), which is a defect in this gate, not in the
	 * product.</p>
	 */
	public static String sourceFingerprint(ProductProfile profile, Path workspaceRoot) {
		if (workspaceRoot == null || profile == null) return "unavailable";
		List<String> entries = new ArrayList<>();
		try {
			for (String relativeDir : profile.sourceRoots) {
				Path base = workspaceRoot.resolve(relativeDir);
				if (!Files.isDirectory(base)) continue;
				try (Stream<Path> stream = Files.walk(base)) {
					List<Path> files = new ArrayList<>();
					stream.filter(Files::isRegularFile).forEach(files::add);
					for (Path file : files) {
						String relative = workspaceRoot.relativize(file).toString().replace('\\', '/');
						entries.add(relative + '\u0000' + sha256(Files.readAllBytes(file)) + '\n');
					}
				}
			}
			for (String buildFile : profile.buildFiles) {
				Path file = workspaceRoot.resolve(buildFile);
				if (!Files.isRegularFile(file)) continue;
				entries.add(buildFile + '\u0000' + sha256(Files.readAllBytes(file)) + '\n');
			}
		} catch (Throwable t) {
			return "unavailable";
		}
		Collections.sort(entries);
		return sha256(String.join("", entries).getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/** 从当前工作目录向上找到含 `core/build.gradle` 与 `core/src` 的仓库根；找不到返回 {@code null}。 */
	public static Path detectWorkspaceRoot() {
		try {
			Path base = Paths.get("").toAbsolutePath();
			while (base != null) {
				if (Files.isRegularFile(base.resolve("core/build.gradle")) && Files.isDirectory(base.resolve("core/src"))) {
					return base;
				}
				base = base.getParent();
			}
		} catch (Throwable ignored) {
			// fall through
		}
		return null;
	}

	// -----------------------------------------------------------------------------------------
	// 规范文本诊断（不参与判定）
	// -----------------------------------------------------------------------------------------

	/**
	 * 诊断读数：把产物里的类与当前构建输出做**规范文本**比对（忽略 relocation 改名）。
	 *
	 * <p>它看不见方法体，所以"stamp 判 STALE 而本方法判 FRESH"是正常且有用的读数：它证明红是 stamp 判出来的，
	 * 不是被更弱的门先拒。保留它也是为了不缩历史覆盖面（{@link #CANONICAL_CLASSES} 多一个类）。</p>
	 */
	public static Verdict canonicalVerdict(Path product, Path workspaceRoot) {
		if (product == null) return Verdict.INCONCLUSIVE;
		int compared = 0;
		int stale = 0;
		int inconclusive = 0;
		for (String resource : CANONICAL_CLASSES) {
			byte[] loaded;
			try {
				loaded = readLoaded(resource, product);
			} catch (Throwable t) {
				continue;
			}
			Path builtDir = workspaceRoot == null ? null : workspaceRoot.resolve("core/build/classes/java/main");
			Path built = builtDir == null ? null : builtDir.resolve(resource);
			if (built == null || !Files.isRegularFile(built)) continue;
			byte[] builtBytes;
			try {
				builtBytes = Files.readAllBytes(built);
			} catch (Throwable t) {
				inconclusive++;
				continue;
			}
			Verdict one = judge(loaded, builtBytes);
			compared++;
			if (one == Verdict.STALE) stale++;
			else if (one == Verdict.INCONCLUSIVE) inconclusive++;
		}
		if (compared == 0) return Verdict.INCONCLUSIVE;
		if (stale > 0) return Verdict.STALE;
		if (inconclusive > 0) return Verdict.INCONCLUSIVE;
		return Verdict.FRESH;
	}

	/**
	 * 纯函数：两侧字节在 relocation 归一化之后是否一致（规范文本判定的单类版本，**诊断用途**）。
	 */
	public static Verdict judge(byte[] loaded, byte[] built) {
		if (loaded == null || built == null) return Verdict.INCONCLUSIVE;
		String a = canonical(loaded);
		String b = canonical(built);
		if (a.startsWith("unparsable") || b.startsWith("unparsable")) return Verdict.INCONCLUSIVE;
		return a.equals(b) ? Verdict.FRESH : Verdict.STALE;
	}

	/**
	 * 把 class 抽成与常量池编号无关的规范文本，并把重定位包名还原成原始名。
	 *
	 * <p><b>为什么不能直接对整段字节做归一化</b>（实测，{@code docs/adversarial/08-af-x01-agent-freshness.md}）：
	 * shadowJar 不只改包名，还会重排常量池、改写 `InnerClasses`/`BootstrapMethods` 等结构，于是"把
	 * {@code remold/internal/asm} 替换回 {@code org/objectweb/asm} 再比整体哈希"**仍然不等**。</p>
	 *
	 * <p>规范文本只保留与常量池编号无关的成分：类名/父类/接口、字段与方法的 access+name+descriptor、全部字符串与
	 * 数字常量（排序后）。body 的字节码指令不出现在里面——所以它只是诊断读数，判定以 stamp 为准。</p>
	 */
	static String canonical(byte[] bytes) {
		try {
			org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
			StringBuilder sb = new StringBuilder();
			sb.append(reader.getClassName()).append('|').append(reader.getSuperName()).append('|');
			String[] interfaces = reader.getInterfaces();
			java.util.Arrays.sort(interfaces);
			sb.append(String.join(",", interfaces)).append('|');
			List<String> fieldLines = new ArrayList<>();
			List<String> methodLines = new ArrayList<>();
			Set<String> constants = new java.util.TreeSet<>();
			reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
				@Override
				public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
				                                                 String signature, Object value) {
					fieldLines.add(access + " " + name + " " + desc);
					if (value != null) constants.add("F:" + name + "=" + value);
					return null;
				}

				@Override
				public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc,
				                                                   String signature, String[] exceptions) {
					methodLines.add(access + " " + name + " " + desc);
					return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
						@Override
						public void visitLdcInsn(Object value) {
							if (value instanceof String || value instanceof Integer || value instanceof Long
								|| value instanceof Float || value instanceof Double) {
								constants.add("C:" + value);
							}
						}
					};
				}
			}, 0);
			Collections.sort(fieldLines);
			Collections.sort(methodLines);
			sb.append(String.join(";", fieldLines)).append('|');
			sb.append(String.join(";", methodLines)).append('|');
			sb.append(String.join(";", constants));
			String text = sb.toString();
			for (String prefix : RELOCATED_PREFIXES) {
				text = text.replace(prefix.replace('.', '/'), "org/objectweb/asm");
				text = text.replace(prefix, "org.objectweb.asm");
			}
			return sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (Throwable t) {
			return "unparsable:" + t.getClass().getSimpleName();
		}
	}

	/**
	 * The classes to compare for one product: the profile's required classes (an anchor the product must carry) plus
	 * every class the stamp declares it covers.
	 *
	 * <p>The second half is not optional: the plugin stamp enumerates all of its production classes, and a judge that
	 * only looked at the anchor would report {@code stamp-count} for the other 23 while never checking their bytes.
	 * A class the stamp declares but the product lacks is a {@code product} failure, which is exactly what a dropped
	 * entry should look like.</p>
	 */
	static String[] stampedClasses(ProductProfile profile, String stampText) {
		java.util.LinkedHashSet<String> resources = new java.util.LinkedHashSet<>();
		for (String required : profile.stampClasses) resources.add(required);
		if (stampText != null) {
			for (String line : stampText.split("\n")) {
				if (!line.startsWith("stamp.class.")) continue;
				int suffix = line.lastIndexOf(".post=");
				if (suffix < 0) suffix = line.lastIndexOf(".pre=");
				if (suffix < 0) continue;
				String resource = line.substring("stamp.class.".length(), suffix);
				if (!resource.isEmpty()) resources.add(resource);
			}
		}
		return resources.toArray(new String[0]);
	}

	/** 规范摘要（{@link #canonical(byte[])}），供载体直接断言。 */
	public static String canonicalDigest(byte[] bytes) {
		return canonical(bytes);
	}

	/**
	 * Judge the plugin product from the container the JVM really loaded it from.
	 *
	 * <p>The stamp is read from {@code origin} - the resolved container - and never from the build directory: a stamp
	 * sitting next to what we <em>meant</em> to load can only describe that other thing. The class bytes are read
	 * from the same container, and their digest is reported as {@code artifact.class.entry.sha256}.</p>
	 *
	 * <p>That digest proves which entry was read out of the product. It is <b>not</b> the bytes the JVM finally
	 * defined: every {@code ClassFileTransformer} that touched the class sits between the two.</p>
	 */
	public static StampVerdict judgePlugin(Path workspaceRoot) {
		Resolution resolution = resolvePluginOrigin();
		Map<String, String> prelude = new LinkedHashMap<>();
		prelude.put("plugin.origin", resolution.origin == null ? "unknown" : resolution.origin.toString());
		prelude.put("plugin.origin.via", resolution.via);
		diagnosticPluginSources(prelude);
		if (resolution.origin == null) {
			prelude.put("plugin.origin.detail", resolution.detail);
			return new StampVerdict(Verdict.INCONCLUSIVE, "origin-ambiguous", prelude);
		}
		StampVerdict judged = inspect(PLUGIN_MIXIN_PROFILE, resolution.origin, workspaceRoot);
		Map<String, String> merged = new LinkedHashMap<>(prelude);
		merged.putAll(judged.readings);
		String anchorEntry = PLUGIN_MIXIN_PROFILE.stampClasses[0];
		String bytes = merged.get("product." + anchorEntry);
		merged.put("artifact.class.entry.sha256", bytes == null ? "missing" : bytes);
		return new StampVerdict(judged.verdict, judged.reason, merged);
	}

	/** Locates a product; a seam so tests can prove a locator is never consulted. */
	public interface ProductSource {
		Located locate();
	}

	/**
	 * Judge every product a carrier needs, and merge the answers.
	 *
	 * <p>Only the products listed for that carrier are judged: a carrier that never loads the plugin must not turn
	 * inconclusive just because no plugin exists on the machine.</p>
	 */
	public static StampVerdict checkRequiredProducts(String carrierId, Path workspaceRoot) {
		return checkRequiredProducts(carrierId, workspaceRoot, AgentFreshness::locateProduct,
			() -> new Located(resolvePluginOrigin().origin, "plugin-origin"));
	}

	public static StampVerdict checkRequiredProducts(String carrierId, Path workspaceRoot, ProductSource agentSource,
	                                                 ProductSource pluginSource) {
		String[] required = requiredProducts(carrierId);
		Map<String, String> readings = new LinkedHashMap<>();
		readings.put("carrier", carrierId);
		readings.put("carrier.required.products", String.join(",", required));
		List<Verdict> verdicts = new ArrayList<>();
		for (String productId : required) {
			StampVerdict judged;
			if (AGENT_PRODUCT_ID.equals(productId)) {
				Located located = agentSource == null ? new Located(null, "none") : agentSource.locate();
				judged = inspect(AGENT_PROFILE, located == null ? null : located.product, workspaceRoot);
			} else if (PLUGIN_PRODUCT_ID.equals(productId)) {
				Located located = pluginSource == null ? new Located(null, "none") : pluginSource.locate();
				judged = inspect(PLUGIN_MIXIN_PROFILE, located == null ? null : located.product, workspaceRoot);
			} else {
				judged = new StampVerdict(Verdict.INCONCLUSIVE, "product-unknown", readings);
			}
			verdicts.add(judged.verdict);
			for (Map.Entry<String, String> entry : judged.readings.entrySet()) {
				readings.put(productId + "." + entry.getKey(), entry.getValue());
			}
		}
		Verdict merged = mergeVerdicts(verdicts.toArray(new Verdict[0]));
		return new StampVerdict(merged, String.join(",", required), readings);
	}

	// -----------------------------------------------------------------------------------------
	// 多产品合并 / 产物条目摘要 / 源码清单
	// -----------------------------------------------------------------------------------------

	/**
	 * Combine per-product verdicts into one answer.
	 *
	 * <p>The rule is deliberately not "any FRESH wins": a plugin that could not be identified is not excused by a
	 * healthy agent, otherwise a product that never loaded reads as "everything is fresh". STALE outranks
	 * INCONCLUSIVE because a stale product is a definite statement, while an unidentifiable one is only an absence.</p>
	 */
	public static Verdict mergeVerdicts(Verdict... verdicts) {
		boolean sawStale = false;
		boolean sawInconclusive = false;
		boolean sawAny = false;
		for (Verdict verdict : verdicts) {
			if (verdict == null) {
				sawInconclusive = true;
				sawAny = true;
				continue;
			}
			sawAny = true;
			if (verdict == Verdict.STALE) sawStale = true;
			if (verdict == Verdict.INCONCLUSIVE) sawInconclusive = true;
		}
		if (!sawAny) return Verdict.INCONCLUSIVE;
		if (sawStale) return Verdict.STALE;
		if (sawInconclusive) return Verdict.INCONCLUSIVE;
		return Verdict.FRESH;
	}

	/**
	 * Digest over every entry of a product, identical for the jar and the directory form.
	 *
	 * <p>Entry path plus the sha256 of its decompressed content, sorted by path, joined with NUL, then hashed. The
	 * stamp entry itself is excluded, otherwise a stamp could never describe the product it lives in. This answers
	 * "is this the same set of bytes as the one that was stamped", which per-class hashes cannot answer for classes
	 * nobody listed.</p>
	 *
	 * @return {@code null} when the product cannot be read
	 */
	public static String productEntriesDigest(Path product, String stampEntry) {
		if (product == null) return null;
		List<String> entries = new ArrayList<>();
		try {
			if (Files.isRegularFile(product)) {
				try (ZipFile zip = new ZipFile(product.toFile())) {
					List<? extends ZipEntry> all = java.util.Collections.list(zip.entries());
					for (ZipEntry entry : all) {
						if (entry.isDirectory()) continue;
						if (entry.getName().equals(stampEntry)) continue;
						// `META-INF/MANIFEST.MF` is written by the archive task *after* the stamp is generated, so no
						// stamp can ever contain a digest that covers it; including it here made a freshly built
						// product judge STALE(product). It is a container artefact, not product content: the build's
						// verifier checks its attributes instead (Remold-Plugin-Class / Remold-Plugin-Name).
						if (entry.getName().equals(MANIFEST_ENTRY)) continue;
						try (InputStream in = zip.getInputStream(entry)) {
							entries.add(entry.getName() + '\u0000' + sha256(in.readAllBytes()) + '\n');
						}
					}
				}
			} else if (Files.isDirectory(product)) {
				List<Path> files = new ArrayList<>();
				try (java.util.stream.Stream<Path> walk = Files.walk(product)) {
					walk.filter(Files::isRegularFile).forEach(files::add);
				}
				for (Path file : files) {
					String relative = product.relativize(file).toString().replace('\\', '/');
					if (relative.equals(stampEntry)) continue;
					entries.add(relative + '\u0000' + sha256(Files.readAllBytes(file)) + '\n');
				}
			} else {
				return null;
			}
		} catch (Throwable t) {
			return null;
		}
		entries.sort(String::compareTo);
		// Same construction as the producers (`stampEntriesDigest`): one `path NUL content sha256 LF` record per
		// entry, sorted by record, hashed once. The earlier form (`path sha` records joined by NUL) is a different
		// string for the same set, so a freshly built product could never match its own stamp.
		StringBuilder joined = new StringBuilder();
		for (String entry : entries) joined.append(entry);
		return sha256(joined.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/**
	 * Manifest of the files the fingerprint covers, for the profile's roots and build files.
	 *
	 * <p>Two sides can agree on a combined fingerprint while disagreeing about which files went into it; the manifest
	 * is what makes that difference visible. Returns {@code null} when the workspace cannot be read.</p>
	 */
	public static String sourcesManifest(ProductProfile profile, Path workspaceRoot) {
		if (workspaceRoot == null || profile == null) return null;
		List<String> entries = new ArrayList<>();
		try {
			for (String relativeDir : profile.sourceRoots) {
				Path root = workspaceRoot.resolve(relativeDir);
				if (!Files.isDirectory(root)) continue;
				List<Path> files = new ArrayList<>();
				try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
					walk.filter(Files::isRegularFile).forEach(files::add);
				}
				for (Path file : files) {
					entries.add(workspaceRoot.relativize(file).toString().replace('\\', '/'));
				}
			}
			for (String buildFile : profile.buildFiles) {
				Path file = workspaceRoot.resolve(buildFile);
				if (Files.isRegularFile(file)) entries.add(buildFile);
			}
		} catch (Throwable t) {
			return null;
		}
		entries.sort(String::compareTo);
		// Same construction as the producers (`stampSourcesManifest` / `stampSourcesManifest`): a `count=<N>` line
		// followed by one line per path. Joining the paths with NUL instead made every product's manifest disagree
		// with its own build.
		StringBuilder joined = new StringBuilder();
		joined.append("count=").append(entries.size()).append('\n');
		for (String entry : entries) joined.append(entry).append('\n');
		return sha256(joined.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	// -----------------------------------------------------------------------------------------
	// IO / 杂项
	// -----------------------------------------------------------------------------------------

	/** 从产物里读一个类：产物是 jar 就解压读，是目录就用同名相对路径。 */
	public static byte[] readLoaded(String resource, Path product) throws Throwable {
		if (product == null) throw new IllegalStateException("unknown product");
		if (Files.isRegularFile(product)) {
			try (ZipFile zip = new ZipFile(product.toFile())) {
				ZipEntry entry = zip.getEntry(resource);
				if (entry == null) throw new IllegalStateException("not in " + product + ": " + resource);
				try (InputStream in = zip.getInputStream(entry)) {
					return in.readAllBytes();
				}
			}
		}
		if (Files.isDirectory(product)) {
			Path file = product.resolve(resource);
			if (!Files.isRegularFile(file)) throw new IllegalStateException("not in " + product + ": " + resource);
			return Files.readAllBytes(file);
		}
		throw new IllegalStateException("unreadable product " + product);
	}

	/** 人类可读的产物描述（jar 名字/目录），用于失败消息里点名"到底跑的哪个产物"。 */
	public static String describeProduct(Path product) {
		if (product == null) return "unknown product";
		return Files.isDirectory(product) ? "directory " + product : "jar " + product.getFileName();
	}

	private static String describeLocated(Located located) {
		if (located.product == null) return "unknown (locator=" + located.via + ")";
		return located.product + " (via " + located.via + ")";
	}

	/** 当前 git 状态：只读 HEAD 与分支名，脏标记由是否存在未提交改动决定。 */
	public static String gitState() {
		String head = run("git", "rev-parse", "--short", "HEAD");
		String branch = run("git", "rev-parse", "--abbrev-ref", "HEAD");
		String dirty = run("git", "status", "--porcelain").isEmpty() ? "clean" : "DIRTY";
		return "sha=" + head + " branch=" + branch + " tree=" + dirty;
	}

	private static String run(String... command) {
		try {
			Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
			String out = new String(process.getInputStream().readAllBytes()).trim();
			process.waitFor();
			return out;
		} catch (Throwable t) {
			return "unavailable";
		}
	}

	private static String sha256(byte[] bytes) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
			StringBuilder sb = new StringBuilder();
			for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
			return sb.toString();
		} catch (Throwable t) {
			return "unavailable";
		}
	}

	private static int parseInt(String value) {
		try {
			return Integer.parseInt(value.trim());
		} catch (Throwable t) {
			return -1;
		}
	}

	private static void copyIfPresent(Map<String, String> fields, Map<String, String> readings, String key) {
		String value = fields.get(key);
		if (value != null) readings.put(key, value);
	}
}
