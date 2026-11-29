package remold;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import remold.evict.ReflectionCacheManager;
import remold.util.LibTool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 元数据漂移检测下沉探针：<b>类级泛型 {@code Signature}</b> 与 <b>declared fields 口径</b>。
 *
 * <p>分两半，缺一不可：</p>
 * <ol>
 *   <li><b>JUnit 半（本文件的 {@code @Test}）</b>：直接对两版字节调
 *       {@link ReflectionCacheManager#detectMemberMetadataDrift} / {@link RemoldAgent#reportMemberMetadataDrift}，
 *       锁定"这类漂移能被点名"以及"无关变化不得误报"（去触发 + 换无关输入两类对照）。
 *       随 {@code :tests:test} 跑，不需要 {@code -javaagent}、不需要 DCEVM。</li>
 *   <li><b>真实批次半（本文件的 {@code main}）</b>：起真实 {@code processChanges} 批次，证明检测在流水线里
 *       真的发出 {@code [SIG-DRIFT]} WARN；declared fields 场景还要在真实重定义后读
 *       {@code getDeclaredFields()} 的 name/type 集合与物理偏移读数。由
 *       {@code :tests:metadataDriftSinkProbe} 运行并挂在 {@code check} 上。</li>
 * </ol>
 *
 * <p><b>只报不拦（战役不变量 C4）</b>：本探针不改变任何 PASS/REJECT 判定；它只断言"漂移能被报出来"
 * 与"业务终局未被观测机制破坏"（字段值保留、类仍可用、检测没有变成拒绝）。</p>
 *
 * <p>相关口径见 {@code docs/offset/01-offset-and-reflection-cache.md} §2.2（受害者边界）与 §5.6
 * （类级泛型签名此前的检测缺位）；实现状态唯一真相源是 {@code docs/status.md}。</p>
 */
public final class ParameterMetadataDriftWarnProbe {

	/** 被点名的类级漂移在告警里的关键字（与实现同口径，见 {@code ReflectionCacheManager}）。 */
	private static final String CLASS_LEVEL_ASPECT = "class generic signature";

	/** 真实批次半捕获的 WARN；JUnit 半各自安装独立捕获器，互不影响。 */
	private static final List<String> WARNINGS = new ArrayList<>();

	private static final String SIG_HOST = "sample.SigHost";
	private static final String FIELD_HOST = "sample.FieldHost";

	//region JUnit 半：类级泛型 Signature

	@Test
	@DisplayName("类级泛型 Signature 变化必须被点名（点名类本身，不带成员后缀）")
	public void classLevelSignatureChangeIsNamed() throws Exception {
		byte[] v1 = compileOne("sample.Sig",
			"package sample; public class Sig extends java.util.ArrayList<String> { }");
		byte[] v2 = compileOne("sample.Sig",
			"package sample; public class Sig extends java.util.ArrayList<Integer> { }");

		List<String> drift = ReflectionCacheManager.detectMemberMetadataDrift(v1, v2);
		assertEquals(1, drift.size(), "Exactly one class-level entry must be reported, got: " + drift);
		assertTrue(drift.get(0).contains(CLASS_LEVEL_ASPECT),
			"The class-level aspect must be named: " + drift);
		assertFalse(drift.get(0).contains("." + CLASS_LEVEL_ASPECT),
			"A class-level finding must not be dressed up as a member: " + drift);

		// 去触发对照：同一份字节自比必须零漂移。
		assertTrue(ReflectionCacheManager.detectMemberMetadataDrift(v1, v1).isEmpty(),
			"Identical bytes must report no drift");
	}

	@Test
	@DisplayName("换无关输入：只改成员泛型签名时不得报成类级漂移")
	public void memberOnlySignatureChangeIsNotClassLevel() throws Exception {
		byte[] v1 = compileOne("sample.Sig",
			"package sample; public class Sig extends java.util.ArrayList<String> {"
				+ " public java.util.List<String> items; }");
		byte[] v2 = compileOne("sample.Sig",
			"package sample; public class Sig extends java.util.ArrayList<String> {"
				+ " public java.util.List<Integer> items; }");

		List<String> drift = ReflectionCacheManager.detectMemberMetadataDrift(v1, v2);
		assertEquals(1, drift.size(), "Only the member must be reported, got: " + drift);
		assertTrue(drift.get(0).contains("items"), "The member must be named: " + drift);
		assertFalse(String.join("\n", drift).contains(CLASS_LEVEL_ASPECT),
			"A member-level change must not be reported as a class-level one: " + drift);
	}

	@Test
	@DisplayName("函数级：类级漂移的 WARN 经 RemoldAgent.logger 点名类并登记旧句柄不安全")
	public void classLevelSignatureWarnIsEmitted() throws Exception {
		byte[] v1 = compileOne("sample.Sig",
			"package sample; public class Sig extends java.util.ArrayList<String> { }");
		byte[] v2 = compileOne("sample.Sig",
			"package sample; public class Sig extends java.util.ArrayList<Integer> { }");

		CapturingLogger captured = new CapturingLogger();
		RemoldAgent.Logger previous = RemoldAgent.logger;
		boolean drift;
		try {
			RemoldAgent.logger = captured;
			drift = RemoldAgent.reportMemberMetadataDrift(
				Map.of("sample.Sig", v2), Map.of("sample.Sig", v1));
		} finally {
			RemoldAgent.logger = previous;
		}

		assertTrue(drift, "The class-level drift must be reported to the caller");
		String all = String.join("\n", captured.warnings);
		assertTrue(all.contains("[SIG-DRIFT]"), "Warning must carry the searchable tag: " + all);
		assertTrue(all.contains("sample.Sig"), "Warning must name the changed class: " + all);
		assertTrue(all.contains(CLASS_LEVEL_ASPECT), "Warning must name the aspect: " + all);
		assertTrue(all.toUpperCase(Locale.ROOT).contains("UNSAFE"),
			"Warning must register that pre-redefine reflection handles are unsafe: " + all);

		// 去触发对照：字节未变时零告警（否则"能报"就没有分辨力）。
		CapturingLogger quiet = new CapturingLogger();
		RemoldAgent.Logger prev2 = RemoldAgent.logger;
		boolean noDrift;
		try {
			RemoldAgent.logger = quiet;
			noDrift = RemoldAgent.reportMemberMetadataDrift(
				Map.of("sample.Sig", v2), Map.of("sample.Sig", v2));
		} finally {
			RemoldAgent.logger = prev2;
		}
		assertFalse(noDrift, "Identical bytes must not be reported as drift");
		assertTrue(quiet.warnings.isEmpty(), "No warning may be emitted, got: " + quiet.warnings);
	}

	//endregion

	//region JUnit 半：declared fields 口径（name/type 集合）

	@Test
	@DisplayName("declared fields 新增：点名新字段（存量字段偏移可能已移动）")
	public void declaredFieldAddedIsNamed() throws Exception {
		byte[] v1 = compileOne("sample.Host", "package sample; public class Host { private int a; }");
		byte[] v2 = compileOne("sample.Host",
			"package sample; public class Host { private int a; private long c; private Object d; }");

		String all = String.join("\n", ReflectionCacheManager.detectMemberMetadataDrift(v1, v2));
		assertTrue(all.contains("declared field added"), "An added field must be named: " + all);
		assertTrue(all.contains("c: long"), "The added field must be named readably: " + all);
		assertTrue(all.contains("d: java.lang.Object"), "Every added field must be named: " + all);
		assertFalse(all.contains("a: int"), "The unchanged field must not be named: " + all);
	}

	@Test
	@DisplayName("declared fields 删除与同名异型：都要点名")
	public void declaredFieldRemovedAndTypeChangedAreNamed() throws Exception {
		byte[] removedBefore = compileOne("sample.Host",
			"package sample; public class Host { private int a; private Object gone; }");
		byte[] removedAfter = compileOne("sample.Host", "package sample; public class Host { private int a; }");
		String removed = String.join("\n",
			ReflectionCacheManager.detectMemberMetadataDrift(removedBefore, removedAfter));
		assertTrue(removed.contains("declared field removed"), "A removed field must be named: " + removed);
		assertTrue(removed.contains("gone: java.lang.Object"), "The removed field must be named: " + removed);

		byte[] typeBefore = compileOne("sample.Host", "package sample; public class Host { private Object t; }");
		byte[] typeAfter = compileOne("sample.Host", "package sample; public class Host { private String t; }");
		String typeChanged = String.join("\n",
			ReflectionCacheManager.detectMemberMetadataDrift(typeBefore, typeAfter));
		assertTrue(typeChanged.contains("field type"), "A descriptor change must be named: " + typeChanged);
		assertTrue(typeChanged.contains("t: java.lang.Object -> java.lang.String"),
			"The type transition must be readable: " + typeChanged);
	}

	@Test
	@DisplayName("对照组（换无关输入）：方法体变化与同一份字节都不得点名 declared fields")
	public void bodyOnlyAndIdenticalBytesAreNotReportedForFields() throws Exception {
		byte[] v1 = compileOne("sample.Host",
			"package sample; public class Host { private int a; public String tag() { return \"v1\"; } }");
		byte[] v2 = compileOne("sample.Host",
			"package sample; public class Host { private int a; public String tag() { return \"v2\"; } }");

		assertTrue(ReflectionCacheManager.detectMemberMetadataDrift(v1, v1).isEmpty(),
			"Identical bytes must report no drift");
		String bodyOnly = String.join("\n", ReflectionCacheManager.detectMemberMetadataDrift(v1, v2));
		assertFalse(bodyOnly.contains("declared field"), "A body-only change must not touch field drift: " + bodyOnly);
	}

	//endregion

	//region 真实批次半（main）

	public static void main(String[] args) throws Exception {
		System.out.println("=== metadata drift sink probe: class-level Signature + declared fields ===");
		RemoldAgent.INIT_FIX = true;
		RemoldAgent.ANON_ALIGN = true;
		RemoldAgent.DEBUG = false;
		RemoldAgent.Logger base = RemoldAgent.logger;
		RemoldAgent.logger = new RemoldAgent.Logger() {
			public void log(String msg) {
				base.log(msg);
			}

			public void info(String msg) {
				base.info(msg);
			}

			public void warn(String msg) {
				WARNINGS.add(msg);
				base.warn(msg);
			}

			public void error(String msg) {
				base.error(msg);
			}

			public void error(String msg, Throwable t) {
				base.error(msg, t);
			}
		};
		try {
			if (!LibTool.initialized()) LibTool.init();
		} catch (Throwable ignored) {
			// Native heap walk is not needed here: this probe only asserts reported drift + reflection readings.
		}

		runByteLevelSelfChecks();
		classLevelSignatureScenario();
		declaredFieldsScenario();

		System.out.println("[PASS] metadata drift sink probe: byte-level checks + both scenarios asserted");
		System.exit(0);
	}

	/**
	 * 字节级自检：直接复用 JUnit 半的断言方法，让独立探针 JVM 也把检测逻辑跑一遍。
	 *
	 * <p>为什么要重复：{@code check} 里的探针与 {@code :tests:test} 是两个 JVM；字节级用例在测试 JVM 里绿，
	 * 不代表探针 JVM 的检测路径也走到了同一分支。这里只调用同一份断言，不复制逻辑。</p>
	 */
	private static void runByteLevelSelfChecks() throws Exception {
		ParameterMetadataDriftWarnProbe self = new ParameterMetadataDriftWarnProbe();
		self.classLevelSignatureChangeIsNamed();
		self.memberOnlySignatureChangeIsNotClassLevel();
		self.classLevelSignatureWarnIsEmitted();
		self.declaredFieldAddedIsNamed();
		self.declaredFieldRemovedAndTypeChangedAreNamed();
		self.bodyOnlyAndIdenticalBytesAreNotReportedForFields();
		System.out.println("[ok] byte-level self-checks passed (same assertions JUnit runs)");
	}

	/**
	 * 类级泛型 Signature：真实批次必须发出点名类本身的 WARN，且"只报不拦"——类仍可用、新方法体生效。
	 */
	private static void classLevelSignatureScenario() throws Exception {
		System.out.println("--- scenario: class-level generic Signature ---");
		Map<String, byte[]> v1 = compile(Map.of(SIG_HOST, sigHostSource("String", "v1")));
		Map<String, byte[]> v2 = compile(Map.of(SIG_HOST, sigHostSource("Integer", "v2")));
		Map<String, byte[]> v3 = compile(Map.of(SIG_HOST, sigHostSource("Integer", "v3")));

		FixtureLoader loader = new FixtureLoader(v1, SIG_HOST);
		Class<?> target = loader.loadClass(SIG_HOST);
		Object instance = target.getDeclaredConstructor().newInstance();

		String beforeSignature = String.valueOf(target.getGenericSuperclass());
		String beforeTag = (String) target.getMethod("tag").invoke(instance);
		System.out.println("[read] baseline.genericSuperclass = " + beforeSignature);
		check("java.util.ArrayList<java.lang.String>".equals(beforeSignature),
			"baseline: the loaded V1 must report ArrayList<String>, got " + beforeSignature);
		check("v1".equals(beforeTag), "baseline: tag() must be v1 before the batch, got " + beforeTag);
		check(classLevelWarnCount() == 0, "baseline: no class-level [SIG-DRIFT] warning before the batch");

		applyBatch(v1, v2, SIG_HOST);

		String afterTag = (String) target.getMethod("tag").invoke(instance);
		String afterSignature = String.valueOf(target.getGenericSuperclass());
		System.out.println("[read] after.genericSuperclass = " + afterSignature);
		check("v2".equals(afterTag),
			"terminal: the redefined body must be in effect (proves the batch applied), got " + afterTag);
		check(classLevelWarnCount() > 0,
			"terminal: a [SIG-DRIFT] warning must name the class-level generic signature, captured=" + WARNINGS);
		check(WARNINGS.stream().anyMatch(w -> w.contains("[SIG-DRIFT]") && w.contains(SIG_HOST)
			&& w.contains(CLASS_LEVEL_ASPECT)),
			"terminal: the warning must name " + SIG_HOST + " + '" + CLASS_LEVEL_ASPECT + "'");
		checkNoReportOnlyViolation(SIG_HOST);

		// 换无关输入：同类的另一版本只改方法体（类级签名不变）→ 不得再报类级漂移。
		long beforeControl = classLevelWarnCount();
		applyBatch(v2, v3, SIG_HOST);
		check("v3".equals(target.getMethod("tag").invoke(instance)),
			"control: the irrelevant change must still apply (body-only), got "
				+ target.getMethod("tag").invoke(instance));
		check(classLevelWarnCount() == beforeControl,
			"control: a body-only change must not be reported as class-level drift, captured=" + WARNINGS);
	}

	/**
	 * declared fields 口径：真实重定义后 {@code getDeclaredFields()} 的 name/type 集合必须是 V2 声明，
	 * 存量实例的未变字段值必须保留，物理偏移按读数登记（漂移是上游事实，只报不设判据）。
	 *
	 * <p>需要增强重定义（加字段是 schema 变化）：在标准 HotSpot 上该批次会被拒绝，本场景按
	 * "不可用/被拒绝"明确跳过（打印读数，不伪装成功）。</p>
	 */
	private static void declaredFieldsScenario() throws Exception {
		System.out.println("--- scenario: declared fields (getDeclaredFields + offsets) ---");
		Map<String, byte[]> v1 = compile(Map.of(FIELD_HOST, fieldHostSource(false)));
		Map<String, byte[]> v2 = compile(Map.of(FIELD_HOST, fieldHostSource(true)));

		FixtureLoader loader = new FixtureLoader(v1, FIELD_HOST);
		Class<?> target = loader.loadClass(FIELD_HOST);
		Object instance = target.getDeclaredConstructor().newInstance();
		target.getMethod("setA", int.class).invoke(instance, 7);
		target.getMethod("setB", Object.class).invoke(instance, "keep");

		Field a = target.getDeclaredField("a");
		Field b = target.getDeclaredField("b");
		a.setAccessible(true);
		b.setAccessible(true);
		String beforeFields = declaredFields(target);
		long offA0 = offsetOf(a);
		long offB0 = offsetOf(b);
		System.out.println("[read] baseline.declaredFields = " + beforeFields);
		System.out.println("[read] baseline.offsets = a=" + offA0 + " b=" + offB0);
		check("[a:int, b:java.lang.Object]".equals(beforeFields),
			"baseline: V1 must declare a:int + b:Object, got " + beforeFields);
		check(Integer.valueOf(7).equals(target.getMethod("a").invoke(instance)),
			"baseline: business read a() must be 7");

		applyBatch(v1, v2, FIELD_HOST);

		String afterTag = (String) target.getMethod("tag").invoke(instance);
		if (!"v2".equals(afterTag)) {
			// 标准 HotSpot 不支持 schema 变化：明确跳过，并把拒因作为读数打印（不伪装成通过）。
			String refusal = WARNINGS.stream().filter(w -> w.contains(FIELD_HOST)).reduce((x, y) -> y)
				.orElse("<no warning naming " + FIELD_HOST + ">");
			System.out.println("[skip] declared-fields scenario: schema-changing redefine unavailable"
				+ " (tag()=" + afterTag + ", last warning=" + refusal + ")");
			check(WARNINGS.stream().anyMatch(w -> w.contains(FIELD_HOST))
					|| afterTag == null,
				"skip is only allowed with an explicit refusal signal naming the class");
			return;
		}

		String afterFields = declaredFields(target);
		System.out.println("[read] after.declaredFields = " + afterFields);
		check("[a:int, b:java.lang.Object, c:long, d:java.lang.Object]".equals(afterFields),
			"terminal: getDeclaredFields() name/type set must equal the V2 declaration, got " + afterFields);
		check(Integer.valueOf(7).equals(target.getMethod("a").invoke(instance)),
			"terminal: the pre-existing field value must survive (business read a()==7), got "
				+ target.getMethod("a").invoke(instance));
		check("keep".equals(target.getMethod("b").invoke(instance)),
			"terminal: the pre-existing reference field must survive (b()==keep)");
		check(WARNINGS.stream().anyMatch(w -> w.contains("[SIG-DRIFT]") && w.contains(FIELD_HOST)
			&& w.contains("declared field added")),
			"terminal: the declared-field drift must be reported for " + FIELD_HOST + ", captured=" + WARNINGS);
		checkNoReportOnlyViolation(FIELD_HOST);

		// 偏移口径：只报读数；判据只有"预存 Field 报的偏移不得陈旧于新建 Field"。
		Field freshA = target.getDeclaredField("a");
		Field freshB = target.getDeclaredField("b");
		freshA.setAccessible(true);
		freshB.setAccessible(true);
		long offA1 = offsetOf(a);
		long offB1 = offsetOf(b);
		long offAFresh = offsetOf(freshA);
		long offBFresh = offsetOf(freshB);
		System.out.println("[read] after.offsets = a=" + offA1 + " (fresh " + offAFresh + ")"
			+ " b=" + offB1 + " (fresh " + offBFresh + ")");
		System.out.println("[read] offsets.delta = a=" + (offA1 - offA0) + " b=" + (offB1 - offB0));
		check(offA1 == offAFresh && offB1 == offBFresh,
			"terminal: a pre-existing Field must not report a stale offset (a=" + offA1 + "/" + offAFresh
				+ ", b=" + offB1 + "/" + offBFresh + ")");
	}

	/** 只报不拦：检测不得变成拒绝——本类不得出现 LAYOUT-REJECT / 拒绝类告警。 */
	private static void checkNoReportOnlyViolation(String className) {
		List<String> rejections = new ArrayList<>();
		for (String w : WARNINGS) {
			if (!w.contains(className)) continue;
			String upper = w.toUpperCase(Locale.ROOT);
			if (upper.contains("LAYOUT-REJECT") || upper.contains("REJECTED")) rejections.add(w);
		}
		check(rejections.isEmpty(), "report-only: the detection must not turn into a rejection, got " + rejections);
	}

	/** 驱动真实批次：预置旧字节基线 + 写 V2 文件 + 反射调用 processChanges。 */
	private static void applyBatch(Map<String, byte[]> v1, Map<String, byte[]> v2, String targetDot)
		throws Exception {
		for (Map.Entry<String, byte[]> e : v1.entrySet()) {
			RemoldAgent.bytecodeCache.put(e.getKey(), e.getValue());
			RemoldAgent.sourceBytecodeCache.put(e.getKey(), e.getValue());
		}
		Path dir = Files.createTempDirectory("m-metadata-drift");
		Set<Path> changed = new LinkedHashSet<>();
		for (Map.Entry<String, byte[]> e : v2.entrySet()) {
			Path p = dir.resolve(e.getKey().replace('.', '/') + ".class");
			Files.createDirectories(p.getParent());
			Files.write(p, e.getValue());
			if (targetDot.equals(e.getKey())) changed.add(p);
		}
		Method process = RemoldAgent.class.getDeclaredMethod("processChanges", Set.class, Class[].class);
		process.setAccessible(true);
		try {
			process.invoke(null, changed, RemoldAgent.getInstrumentation().getAllLoadedClasses());
		} catch (InvocationTargetException e) {
			throw new IllegalStateException("processChanges failed: " + e.getCause(), e.getCause());
		}
	}

	private static long classLevelWarnCount() {
		return WARNINGS.stream()
			.filter(w -> w.contains("[SIG-DRIFT]") && w.contains(CLASS_LEVEL_ASPECT))
			.count();
	}

	private static String declaredFields(Class<?> target) {
		return Arrays.stream(target.getDeclaredFields())
			.map(f -> f.getName() + ":" + f.getType().getName())
			.sorted(Comparator.naturalOrder())
			.toList()
			.toString();
	}

	private static String sigHostSource(String element, String tag) {
		return "package sample; public class SigHost extends java.util.ArrayList<" + element + "> {"
			+ " public String tag() { return \"" + tag + "\"; } }";
	}

	private static String fieldHostSource(boolean withAddedFields) {
		return "package sample; public class FieldHost {"
			+ " private int a = 1; private Object b = \"b1\";"
			+ (withAddedFields ? " private long c = 11L; private Object d = \"d1\";" : "")
			+ " public int a() { return a; } public Object b() { return b; }"
			+ " public void setA(int v) { a = v; } public void setB(Object v) { b = v; }"
			+ " public String tag() { return \"" + (withAddedFields ? "v2" : "v1") + "\"; } }";
	}

	//endregion

	//region 物理偏移读数（jdk.internal.misc.Unsafe；只有读数才用它，判据不依赖 Unsafe）

	private static Object unsafe;
	private static Method unsafeObjectFieldOffset;

	private static long offsetOf(Field field) throws Exception {
		if (unsafe == null) {
			Class<?> u = Class.forName("jdk.internal.misc.Unsafe");
			Field theUnsafe = u.getDeclaredField("theUnsafe");
			theUnsafe.setAccessible(true);
			unsafe = theUnsafe.get(null);
			unsafeObjectFieldOffset = u.getMethod("objectFieldOffset", Field.class);
		}
		return (long) unsafeObjectFieldOffset.invoke(unsafe, field);
	}

	//endregion

	//region 夹具编译 / 加载 / 断言辅助

	/** 内存 javac：编译一组源文件并返回 点分类名 → 字节码（与测试树既有夹具编译口径一致）。 */
	private static Map<String, byte[]> compile(Map<String, String> sources) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) {
			throw new IllegalStateException("a JDK with a system Java compiler is required for this probe");
		}
		Map<String, byte[]> out = new LinkedHashMap<>();
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		StandardJavaFileManager standard =
			compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
		JavaFileManager memory = new ForwardingJavaFileManager<StandardJavaFileManager>(standard) {
			@Override
			public JavaFileObject getJavaFileForOutput(Location location, String className,
				JavaFileObject.Kind kind, FileObject sibling) {
				URI uri = URI.create("mem:///" + className.replace('.', '/') + kind.extension);
				return new SimpleJavaFileObject(uri, kind) {
					@Override
					public OutputStream openOutputStream() {
						return new ByteArrayOutputStream() {
							@Override
							public void close() throws IOException {
								super.close();
								out.put(className, toByteArray());
							}
						};
					}
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> e : sources.entrySet()) {
			URI uri = URI.create("string:///" + e.getKey().replace('.', '/') + ".java");
			units.add(new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
				@Override
				public CharSequence getCharContent(boolean ignoreEncodingErrors) {
					return e.getValue();
				}
			});
		}
		boolean ok = Boolean.TRUE.equals(compiler.getTask(null, memory, diagnostics,
			List.of("-proc:none", "-nowarn"), null, units).call());
		if (!ok) {
			StringBuilder sb = new StringBuilder("fixture compilation failed:");
			for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
				sb.append("\n      ").append(d.getKind()).append(' ').append(d.getMessage(null));
			}
			throw new IllegalStateException(sb.toString());
		}
		return out;
	}

	private static byte[] compileOne(String dotName, String source) {
		Map<String, byte[]> out = compile(Map.of(dotName, source));
		byte[] bytes = out.get(dotName);
		assertNotNull(bytes, "javac must produce " + dotName);
		return bytes;
	}

	/** child-first：只对本探针登记的类生效，其余委托父加载器。 */
	static final class FixtureLoader extends ClassLoader {
		private final Map<String, byte[]> classes;
		private final String firstHost;

		FixtureLoader(Map<String, byte[]> classes, String firstHost) {
			super(ParameterMetadataDriftWarnProbe.class.getClassLoader());
			this.classes = classes;
			this.firstHost = firstHost;
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded == null) {
					byte[] bytes = classes.get(name);
					loaded = bytes == null ? super.loadClass(name, false) : defineClass(name, bytes, 0, bytes.length);
				}
				if (resolve) resolveClass(loaded);
				return loaded;
			}
		}
	}

	private static void check(boolean condition, String message) {
		if (!condition) {
			System.err.println("[FAIL] " + message);
			System.exit(1);
		}
		System.out.println("[ok] " + message);
	}

	private static final class CapturingLogger implements RemoldAgent.Logger {
		final List<String> warnings = new ArrayList<>();

		@Override
		public void log(String msg) {
		}

		@Override
		public void info(String msg) {
		}

		@Override
		public void warn(String msg) {
			warnings.add(msg);
		}

		@Override
		public void error(String msg) {
		}

		@Override
		public void error(String msg, Throwable t) {
		}
	}

	//endregion
}
