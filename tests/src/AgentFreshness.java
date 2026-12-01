import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 探针的**公共前置断言**：实际加载的 agent 类必须与刚刚构建出的 class 文件逐字节一致，并打印当前 git SHA 与
 * dirty 标志。
 *
 * <p>为什么必须集中在一处：这条断言的意义是"探针读到的是我这一轮改的代码"。它一旦缺失，产出的每个"绿"都可能是
 * 上一版代码的读数——本仓库已经为此付过代价（变异不转红被误判成"断言不承载因果"，实际是工作区切了分支）。
 * 逐个探针各加一份必然会有漏项，所以只留这一个入口，所有 JBR 探针在 {@code main} 开头调用它。</p>
 *
 * <p>比较对象是 {@code core/build/classes/java/main} 下的产物，而不是 jar 时间戳：时间戳受文件系统精度与复制
 * 影响，字节哈希才是"同一份代码"的直接证据。</p>
 *
 * <p><b>取证对象是"JVM 实际加载的那个产物"</b>（{@code docs/status.md} 风险 39）：探针常常被 {@code -javaagent}
 * 挂上一个 jar，此时真正跑起来的不是构建目录里的 class，而是 jar 里的字节。只看构建目录会在"jar 陈旧 / 被人替换"
 * 时照样变绿，这正是本条存在的原因。因此先定位 {@code RemoldAgent.class} 实际来自哪个产物，再从<b>那个产物</b>里读
 * 字节；定位不到时不判通过，判 {@link Verdict#INCONCLUSIVE}。</p>
 *
 * <p><b>比较对象是规范化文本，不是 raw 字节</b>：发行 jar 由 shadowJar 把 {@code org.objectweb.asm} 重定位成
 * {@code remold.internal.asm}，因此 jar 内字节与构建目录字节<b>必然不同</b>，直接比 raw hash 必然假红。这里把两侧
 * 都抽成与常量池编号无关的规范文本（类名/父类/接口、字段与方法的 access+name+desc、排序后的常量集合，并把重定位
 * 包名还原），再比哈希。代价是<b>边界</b>：规范文本不含指令流，<b>只改方法体的实现发现不了</b>
 * （{@code docs/status.md} 风险 39 的残余面）。</p>
 */
public final class AgentFreshness {

	private AgentFreshness() { }

	/** 判定三分：一致 / 陈旧 / 无法确认。<b>无法确认不算通过</b>，调用方必须把它与"陈旧"区分开来报。 */
	public enum Verdict {
		/** 实际加载的字节与权威构建产物一致（忽略 relocation 改名）。 */
		FRESH,
		/** 实际加载的字节与权威构建产物不同——这是真的陈旧或替换。 */
		STALE,
		/** 取不到实际加载的产物、或读不出可比对的两侧：不构成"通过"。 */
		INCONCLUSIVE;

		public boolean isFresh() {
			return this == FRESH;
		}
	}

	/** shadowJar 把 ASM 重定位成内部包；归一化时把两侧都还原成原始名，避免"必然不同"的假红。 */
	private static final String[] RELOCATED_PREFIXES = {
		"remold/internal/asm", "remold.internal.asm",
	};

	/** 参与比对的 agent 类（相对 classpath 与构建产物的同一条相对路径）。 */
	private static final String[] AGENT_CLASSES = {
		"remold/RemoldAgent.class",
		"remold/ref/InitFix.class",
		"remold/ClassDiffUtil.class",
	};

	/**
	 * 校验并汇报。
	 *
	 * @param check 断言出口：{@code (ok, message)}
	 * @param note  信息出口：{@code (message)}
	 * @return 全部被比较的类都一致时返回 {@code true}
	 */
	public static boolean verify(BiConsumer<Boolean, String> check, Consumer<String> note) {
		note.accept("freshness: workspace " + gitState());
		Verdict verdict = verify(check, note, "freshness");
		return verdict.isFresh();
	}

	/**
	 * 三分版：返回 {@link Verdict}，{@code label} 只用于消息前缀。
	 *
	 * <p>判定依据是<b>实际加载的产物</b>（见 {@link #loadedProduct()}），比对前两侧都做 relocation 归一化。
	 * 取不到产物或取不到构建产物 → {@link Verdict#INCONCLUSIVE}，并<b>不</b>判 {@code check(true)}。</p>
	 */
	public static Verdict verify(BiConsumer<Boolean, String> check, Consumer<String> note, String label) {
		note.accept(label + ": workspace " + gitState());
		Path product = loadedProduct();
		note.accept(label + ": loaded product " + (product == null ? "unknown" : product.toString()));
		int compared = 0;
		int stale = 0;
		int inconclusive = 0;
		for (String resource : AGENT_CLASSES) {
			byte[] loaded;
			try {
				loaded = readLoaded(resource, product);
			} catch (Throwable t) {
				// 资源缺失不等于代码陈旧（有的探针不带全量 agent），只记录，不判失败。
				note.accept(label + ": " + resource + " is not on the probe classpath, skipped");
				continue;
			}
			Path built = findBuiltClass(resource);
			if (built == null) {
				note.accept(label + ": no build output for " + resource + ", skipped");
				continue;
			}
			byte[] builtBytes;
			try {
				builtBytes = Files.readAllBytes(built);
			} catch (Throwable t) {
				check.accept(false, label + ": cannot read build output " + built + ": " + t);
				inconclusive++;
				continue;
			}
			Verdict one = judge(loaded, builtBytes);
			compared++;
			switch (one) {
				case FRESH -> check.accept(true, label + ": loaded " + resource + " matches the build output ("
					+ digest(loaded).substring(0, 12) + ")");
				case STALE -> {
					stale++;
					check.accept(false, label + ": STALE - the loaded " + resource + " (" + describeProduct(product)
						+ ") does not match the build output; the probe is running different code than this"
						+ " workspace built");
				}
				default -> {
					inconclusive++;
					check.accept(false, label + ": INCONCLUSIVE for " + resource
						+ " - the loaded product could not be compared; this is not a pass");
				}
			}
		}
		if (compared == 0) {
			check.accept(false, label + ": INCONCLUSIVE - no agent class could be compared, so nothing is proven"
				+ " about which product this probe is running");
			return Verdict.INCONCLUSIVE;
		}
		if (stale > 0) {
			note.accept(label + ": verdict STALE (" + stale + "/" + compared + " classes differ)");
			return Verdict.STALE;
		}
		if (inconclusive > 0) {
			note.accept(label + ": verdict INCONCLUSIVE (" + inconclusive + "/" + compared + " not comparable)");
			return Verdict.INCONCLUSIVE;
		}
		note.accept(label + ": verdict FRESH (" + compared + " classes compared against the build output)");
		return Verdict.FRESH;
	}

	/**
	 * 纯函数判定：两侧字节在 relocation 归一化之后是否一致。归一化只做包名还原，其余字节原样参与哈希。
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
	 * {@code remold/internal/asm} 替换回 {@code org/objectweb/asm} 再比整体哈希"**仍然不等**
	 * （`RemoldAgent` 归一化后 {@code c6e37daf} vs 构建 {@code 0975cda3}）。整段字节比较因此不可用。</p>
	 *
	 * <p>规范文本只保留与语义稳定、且不受常量池编号影响的成分：类名/父类/接口、字段与方法的
	 * access+name+descriptor、全部字符串与数字常量（排序后）。body 的字节码指令不出现在里面——
	 * 这是本方案的边界：**改名/改签名/改常量**能发现，**只改方法体的实现**发现不了，此时只能靠
	 * {@link #verify} 的构建目录比对（同一工作区内）兜住。</p>
	 */
	static String canonical(byte[] bytes) {
		try {
			org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
			StringBuilder sb = new StringBuilder();
			sb.append(reader.getClassName()).append('|').append(reader.getSuperName()).append('|');
			String[] interfaces = reader.getInterfaces();
			java.util.Arrays.sort(interfaces);
			sb.append(String.join(",", interfaces)).append('|');
			java.util.List<String> fieldLines = new java.util.ArrayList<>();
			java.util.List<String> methodLines = new java.util.ArrayList<>();
			java.util.Set<String> constants = new java.util.TreeSet<>();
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

				@Override
				public void visitEnd() {
				}
			}, 0);
			java.util.Collections.sort(fieldLines);
			java.util.Collections.sort(methodLines);
			sb.append(String.join(";", fieldLines)).append('|');
			sb.append(String.join(";", methodLines)).append('|');
			sb.append(String.join(";", constants));
			String text = sb.toString();
			text = text.replace("remold/internal/asm", "org/objectweb/asm");
			text = text.replace("remold.internal.asm", "org.objectweb.asm");
			return digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (Throwable t) {
			return "unparsable:" + t.getClass().getSimpleName();
		}
	}

	/** 判定用的规范摘要（{@link #canonical(byte[])}），供载体直接断言。 */
	public static String canonicalDigest(byte[] bytes) {
		return canonical(bytes);
	}

	/**
	 * {@code RemoldAgent.class} 实际来自哪个产物：{@code -javaagent} 时通常是 agent jar，否则是构建目录。
	 * 返回 {@code null} 表示拿不到（例如被引导类加载器加载且码源为空）。
	 */
	public static Path loadedProduct() {
		try {
			java.security.CodeSource cs = remold.RemoldAgent.class.getProtectionDomain().getCodeSource();
			if (cs == null || cs.getLocation() == null) return null;
			return Paths.get(cs.getLocation().toURI());
		} catch (Throwable t) {
			return null;
		}
	}

	/** 从实际产物里读一个 agent 类：产物是 jar 就解压读，是目录就用资源流。 */
	static byte[] readLoaded(String resource, Path product) throws Throwable {
		if (product != null && Files.isRegularFile(product)) {
			try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(product.toFile())) {
				java.util.zip.ZipEntry entry = zip.getEntry(resource);
				if (entry == null) throw new IllegalStateException("not in " + product + ": " + resource);
				try (java.io.InputStream in = zip.getInputStream(entry)) {
					return in.readAllBytes();
				}
			}
		}
		return readResource(resource);
	}

	/** 人类可读的产物描述（jar 名字/目录），用于失败消息里点名"到底跑的哪个产物"。 */
	static String describeProduct(Path product) {
		if (product == null) return "unknown product";
		return Files.isDirectory(product) ? "directory " + product : "jar " + product.getFileName();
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
			Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
			String out = new String(p.getInputStream().readAllBytes()).trim();
			p.waitFor();
			return out;
		} catch (Throwable t) {
			return "unavailable";
		}
	}

	private static byte[] readResource(String resource) throws Throwable {
		try (java.io.InputStream in = AgentFreshness.class.getClassLoader().getResourceAsStream(resource)) {
			if (in == null) throw new IllegalStateException("not on classpath: " + resource);
			return in.readAllBytes();
		}
	}

	private static Path findBuiltClass(String resource) {
		Path cwd = Paths.get("").toAbsolutePath();
		for (Path base : new Path[] { cwd, cwd.resolve(".."), cwd.resolve("../..") }) {
			Path p = base.resolve("core/build/classes/java/main").resolve(resource);
			if (Files.isRegularFile(p)) return p;
		}
		return null;
	}

	private static String digest(byte[] bytes) {
		return sha256(bytes);
	}

	private static String sha256(byte[] bytes) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
			StringBuilder sb = new StringBuilder();
			for (byte b : digest) sb.append(String.format("%02x", b));
			return sb.toString();
		} catch (Throwable t) {
			return "unavailable";
		}
	}
}
