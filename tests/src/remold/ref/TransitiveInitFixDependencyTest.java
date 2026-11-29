package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import remold.ClassDiffUtil;
import remold.ClassDiffUtil.ClassDiff;
import remold.InstanceTracker;
import remold.Reflect;
import remold.RemoldAgent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Same-class helper calls in a field initializer hide a transitive field dependency from the direct
 * {@code GETFIELD}/{@code GETSTATIC} scan. The planner must follow those calls when deriving the
 * topological order and the dependency/cycle gates.
 */
class TransitiveInitFixDependencyTest {

	@BeforeEach
	void enableInitFix() {
		RemoldAgent.INIT_FIX = true;
	}

	@AfterEach
	void cleanup() {
		InitFix.endBatchBytecodeView();
	}

	@Test
	void helperFieldReadsArePatchedBeforeTheirCallers() throws Exception {
		String dot = "transitive.HelperHost";
		String v1 = "package transitive;\npublic class HelperHost { public HelperHost() {} }\n";
		String v2 = "package transitive;\npublic class HelperHost {\n"
		            + "  public int first = computeSecond();\n"
		            + "  public int second = 100;\n"
		            + "  public String s1 = formatS2();\n"
		            + "  public String s2 = \"hello\";\n"
		            + "  private int computeSecond() { return second * 3; }\n"
		            + "  private String formatS2() { return \"[\" + s2.toUpperCase() + \"]\"; }\n"
		            + "}\n";
		Map<String, byte[]> oldClasses = compile(Map.of(dot, v1));
		Map<String, byte[]> newClasses = compile(Map.of(dot, v2));
		Class<?> host = Class.forName(dot, true, new ByteLoader(newClasses));
		RemoldAgent.bytecodeCache.put(dot, newClasses.get(dot));

		// The old-version constructor would NPE on `s1 = formatS2()` (s2 is still null there).
		// Allocate a zeroed live instance without running v2's initializers, exactly like a surviving
		// instance that existed before the redefine.
		Object subject = Reflect.UNSAFE.allocateInstance(host);
		resetToDefault(host, subject, "first", "I");
		resetToDefault(host, subject, "second", "I");
		resetToDefault(host, subject, "s1", "Ljava/lang/String;");
		resetToDefault(host, subject, "s2", "Ljava/lang/String;");
		InstanceTracker.register(subject);

		try {
			ClassDiff diff = ClassDiffUtil.diff(oldClasses.get(dot), newClasses.get(dot));
			InitFix.transform(host, newClasses.get(dot), diff);
			InitFix.afterRedefine(host);

			assertEquals(300, read(host, subject, "first"),
				"first must run after the helper-visible second field is patched");
			assertEquals(100, read(host, subject, "second"));
			assertEquals("[HELLO]", read(host, subject, "s1"),
				"s1 must run after the helper-visible s2 field is patched");
			assertEquals("hello", read(host, subject, "s2"));
		} finally {
			InitFix.afterRedefineFailed(host);
		}
	}

	@Test
	void transitiveCycleThroughHelpersIsRejectedAsCyclic() throws Exception {
		String dot = "transitive.CycleHost";
		String v1 = "package transitive;\npublic class CycleHost { public CycleHost() {} }\n";
		String v2 = "package transitive;\npublic class CycleHost {\n"
		            + "  public int a = getB();\n"
		            + "  public int b = getA();\n"
		            + "  private int getB() { return b; }\n"
		            + "  private int getA() { return a; }\n"
		            + "}\n";
		Map<String, byte[]> oldClasses = compile(Map.of(dot, v1));
		Map<String, byte[]> newClasses = compile(Map.of(dot, v2));
		Class<?> host = Class.forName(dot, true, new ByteLoader(newClasses));
		RemoldAgent.bytecodeCache.put(dot, newClasses.get(dot));

		try {
			ClassDiff diff = ClassDiffUtil.diff(oldClasses.get(dot), newClasses.get(dot));
			InitFix.transform(host, newClasses.get(dot), diff);
			InitFix.PatchReport report = InitFix.getLastReport(host);

			assertEquals(InitFix.FieldStatus.REJECTED, report.instanceFields().get("a").status(),
				report.instanceFields().toString());
			assertEquals(InitFix.FieldStatus.REJECTED, report.instanceFields().get("b").status(),
				report.instanceFields().toString());
			assertTrue(report.instanceFields().get("a").reason().contains("cyclic dependency"),
				report.instanceFields().get("a").reason());
			assertTrue(report.instanceFields().get("b").reason().contains("cyclic dependency"),
				report.instanceFields().get("b").reason());
		} finally {
			InitFix.afterRedefineFailed(host);
		}
	}

	@Test
	void callerOfAHelperReadingARejectedCandidateIsRejectedToo() throws Exception {
		String dot = "transitive.RejectedDepHost";
		String v1 = "package transitive;\npublic class RejectedDepHost { public RejectedDepHost() {} }\n";
		String v2 = "package transitive;\npublic class RejectedDepHost {\n"
		            + "  public int bad = System.currentTimeMillis() > 0 ? 1 : 2;\n"
		            + "  public int derived = readBad();\n"
		            + "  private int readBad() { return bad; }\n"
		            + "}\n";
		Map<String, byte[]> oldClasses = compile(Map.of(dot, v1));
		Map<String, byte[]> newClasses = compile(Map.of(dot, v2));
		Class<?> host = Class.forName(dot, true, new ByteLoader(newClasses));
		RemoldAgent.bytecodeCache.put(dot, newClasses.get(dot));

		try {
			ClassDiff diff = ClassDiffUtil.diff(oldClasses.get(dot), newClasses.get(dot));
			InitFix.transform(host, newClasses.get(dot), diff);
			InitFix.PatchReport report = InitFix.getLastReport(host);

			assertEquals(InitFix.FieldStatus.REJECTED, report.instanceFields().get("bad").status(),
				report.instanceFields().toString());
			assertEquals(InitFix.FieldStatus.REJECTED, report.instanceFields().get("derived").status(),
				"a helper read of a rejected candidate must reject the caller too: "
					+ report.instanceFields());
			assertTrue(report.instanceFields().get("derived").reason().contains("reads new instance field 'bad'"),
				report.instanceFields().get("derived").reason());
		} finally {
			InitFix.afterRedefineFailed(host);
		}
	}

	// ---------------------------------------------------------------- helpers

	private static Object read(Class<?> host, Object target, String field) {
		try {
			Field f = host.getDeclaredField(field);
			f.setAccessible(true);
			return f.get(target);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	@SuppressWarnings({"removal", "deprecation"})
	private static void resetToDefault(Class<?> host, Object target, String field, String desc) {
		try {
			Field f = host.getDeclaredField(field);
			long off = Reflect.UNSAFE.objectFieldOffset(f);
			if (desc.charAt(0) == 'L' || desc.charAt(0) == '[') {
				Reflect.UNSAFE.putObject(target, off, null);
			} else {
				Reflect.UNSAFE.putInt(target, off, 0);
			}
		} catch (NoSuchFieldException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final class ByteLoader extends ClassLoader {
		private final Map<String, byte[]> classes;

		ByteLoader(Map<String, byte[]> classes) {
			super(TransitiveInitFixDependencyTest.class.getClassLoader());
			this.classes = classes;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			byte[] bytes = classes.get(name);
			if (bytes == null) throw new ClassNotFoundException(name);
			return defineClass(name, bytes, 0, bytes.length);
		}

		@Override
		public InputStream getResourceAsStream(String name) {
			if (name.endsWith(".class")) {
				byte[] bytes = classes.get(name.substring(0, name.length() - 6).replace('/', '.'));
				if (bytes != null) return new ByteArrayInputStream(bytes);
			}
			return super.getResourceAsStream(name);
		}
	}

	private static Map<String, byte[]> compile(Map<String, String> sources) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) throw new IllegalStateException("tests require a full JDK");
		Map<String, byte[]> output = new LinkedHashMap<>();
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
								output.put(className, toByteArray());
							}
						};
					}
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> entry : sources.entrySet()) {
			URI uri = URI.create("string:///" + entry.getKey().replace('.', '/') + ".java");
			units.add(new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
				@Override
				public CharSequence getCharContent(boolean ignoreEncodingErrors) {
					return entry.getValue();
				}
			});
		}
		boolean ok = Boolean.TRUE.equals(compiler.getTask(null, memory, diagnostics,
			List.of("-proc:none", "-nowarn"), null, units).call());
		if (!ok) {
			StringBuilder sb = new StringBuilder("fixture compilation failed:");
			for (var d : diagnostics.getDiagnostics()) sb.append("\n  ").append(d.getMessage(null));
			throw new IllegalStateException(sb.toString());
		}
		return output;
	}
}
