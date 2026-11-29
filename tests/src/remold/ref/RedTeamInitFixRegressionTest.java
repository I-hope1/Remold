package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import remold.ClassDiffUtil;
import remold.ClassDiffUtil.ClassDiff;
import remold.RemoldAgent;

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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the red-team InitFix / ValueTypeReplay findings. Each test fails when its
 * corresponding guard is removed (cross-class helper expansion, indy/method-ref expansion,
 * this-escaping external calls, non-final virtual dispatch, stale applied records, partial Kotlin
 * equals); BUG-08 lives in {@link ValueTypeReplayTest#kotlinDataClassWithPartialEqualsIsRejected()}.
 */
class RedTeamInitFixRegressionTest {

	private static final class ByteLoader extends ClassLoader {
		ByteLoader() { super(RedTeamInitFixRegressionTest.class.getClassLoader()); }
		Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
	}

	@BeforeEach
	void enableInitFix() {
		RemoldAgent.INIT_FIX = true;
	}

	@AfterEach
	void clearState() {
		System.clearProperty(InitFix.VALUE_REPLAY_PROPERTY);
		InitFix.endBatchBytecodeView();
	}

	// ==================== BUG-01: cross-class deps hidden in same-class helpers ====================

	@Test
	void crossClassCycleHiddenInSameClassHelpersIsRejected() {
		ByteLoader loader = new ByteLoader();
		String aName = "redhid.HycA";
		String bName = "redhid.HycB";
		byte[] aOld = baseOnly(aName);
		byte[] bOld = baseOnly(bName);
		byte[] aNew = readerWithHelper(aName, bName, "y", "x", "readB");
		byte[] bNew = readerWithHelper(bName, aName, "x", "y", "readA");
		Class<?> a = loader.define(aName, aOld);
		Class<?> b = loader.define(bName, bOld);
		InitFix.beginBatchBytecodeView(view(loader, aName, aNew, bName, bNew));
		try {
			InitFix.transform(a, aNew, ClassDiffUtil.diff(aOld, aNew));
			InitFix.transform(b, bNew, ClassDiffUtil.diff(bOld, bNew));
			InitFix.finishBatchTransforms();
			assertEquals(InitFix.FieldStatus.REJECTED, InitFix.getLastReport(a).staticFields().get("x").status(),
				"a cycle hidden behind same-class helpers must fail closed");
			assertEquals(InitFix.FieldStatus.REJECTED, InitFix.getLastReport(b).staticFields().get("y").status(),
				"a cycle hidden behind same-class helpers must fail closed");
			assertTrue(InitFix.pendingPlanForTest(a) == null
				|| InitFix.pendingPlanForTest(a).staticTasks().isEmpty());
		} finally {
			InitFix.afterRedefineFailed(a);
			InitFix.afterRedefineFailed(b);
		}
	}

	@Test
	void crossClassDependencyHiddenInSameClassHelperOrdersProviderFirst() {
		ByteLoader loader = new ByteLoader();
		String readerName = "redhid.HidA";
		String providerName = "redhid.HidB";
		byte[] readerOld = baseOnly(readerName);
		byte[] providerOld = baseOnly(providerName);
		byte[] readerNew = readerWithHelper(readerName, providerName, "y", "x", "readB");
		byte[] providerNew = constantField(providerName, "y", 100);
		Class<?> reader = loader.define(readerName, readerOld);
		Class<?> provider = loader.define(providerName, providerOld);
		InitFix.beginBatchBytecodeView(view(loader, readerName, readerNew, providerName, providerNew));
		try {
			InitFix.transform(reader, readerNew, ClassDiffUtil.diff(readerOld, readerNew));
			InitFix.transform(provider, providerNew, ClassDiffUtil.diff(providerOld, providerNew));
			InitFix.finishBatchTransforms();
			assertEquals(InitFix.FieldStatus.ACCEPTED, InitFix.getLastReport(reader).staticFields().get("x").status());
			assertEquals(InitFix.FieldStatus.ACCEPTED, InitFix.getLastReport(provider).staticFields().get("y").status());
			InitFix.FieldPatchTask task = InitFix.pendingPlanForTest(reader).staticTasks().stream()
				.filter(t -> t.fieldName().equals("x")).findFirst().orElseThrow();
			assertTrue(task.batchDependencies().stream()
					.anyMatch(dep -> dep.host().contains("HidB") && dep.field().equals("y")),
				"the helper body's cross-class read must become a batch edge: " + task.batchDependencies());
			assertEquals(List.of(provider, reader), InitFix.orderBatchHosts(List.of(reader, provider)),
				"the provider must be patched before the hidden consumer");
		} finally {
			InitFix.afterRedefineFailed(reader);
			InitFix.afterRedefineFailed(provider);
		}
	}

	// ==================== BUG-02: value-replay provider ordering ====================

	@Test
	void addedFieldDependsOnSameBatchValueReplayProvider() {
		System.setProperty(InitFix.VALUE_REPLAY_PROPERTY, "true");
		String readerName = "redvr.VrA";
		String providerName = "redvr.VrB";
		Map<String, byte[]> v1 = compile(Map.of(
			"redvr/Vec.java", "package redvr; public record Vec(int x, int y) {}",
			"redvr/VrA.java", "package redvr; public class VrA { public static int base = 1; }",
			"redvr/VrB.java", "package redvr; public class VrB { public static Vec ORIGIN = new Vec(1, 2); }"));
		Map<String, byte[]> v2 = compile(Map.of(
			"redvr/Vec.java", "package redvr; public record Vec(int x, int y) {}",
			"redvr/VrA.java", "package redvr; public class VrA { public static int base = 1; public static int x = VrB.ORIGIN.x() + 1; }",
			"redvr/VrB.java", "package redvr; public class VrB { public static Vec ORIGIN = new Vec(10, 20); }"));
		byte[] vecBytes = v2.get("redvr/Vec");
		RemoldAgent.bytecodeCache.put("redvr.Vec", vecBytes);
		ByteLoader loader = new ByteLoader();
		Class<?> reader = loader.define(readerName, v1.get("redvr/VrA"));
		Class<?> provider = loader.define(providerName, v1.get("redvr/VrB"));
		byte[] readerNew = v2.get("redvr/VrA");
		byte[] providerNew = v2.get("redvr/VrB");
		InitFix.beginBatchBytecodeView(view(loader, readerName, readerNew, providerName, providerNew));
		try {
			InitFix.transform(reader, readerNew, ClassDiffUtil.diff(v1.get("redvr/VrA"), readerNew));
			InitFix.transform(provider, providerNew, ClassDiffUtil.diff(v1.get("redvr/VrB"), providerNew));
			InitFix.finishBatchTransforms();
			assertEquals(InitFix.FieldStatus.ACCEPTED,
				InitFix.getLastReport(provider).valueReplayFields().get("ORIGIN").status(),
				"premise: the provider field must be replayed by ValueTypeReplay");
			assertEquals(InitFix.FieldStatus.ACCEPTED,
				InitFix.getLastReport(reader).staticFields().get("x").status());
			InitFix.FieldPatchTask task = InitFix.pendingPlanForTest(reader).staticTasks().stream()
				.filter(t -> t.fieldName().equals("x")).findFirst().orElseThrow();
			assertTrue(task.batchDependencies().stream()
					.anyMatch(dep -> dep.host().contains("VrB") && dep.field().equals("ORIGIN")),
				"the added field must depend on the same-batch value-replay provider: "
					+ task.batchDependencies());
			assertEquals(List.of(provider, reader), InitFix.orderBatchHosts(List.of(reader, provider)),
				"the value-replay provider must be patched before its consumer");
		} finally {
			RemoldAgent.bytecodeCache.remove("redvr.Vec");
			InitFix.afterRedefineFailed(reader);
			InitFix.afterRedefineFailed(provider);
		}
	}

	// ==================== BUG-03/04/05: SameClassMethods bypasses ====================

	@Test
	void methodReferenceAndLambdaDependenciesAreExpanded() {
		String dotted = "redrm.RefHost";
		Map<String, byte[]> v1 = compile(Map.of(
			"redrm/RefHost.java", "package redrm; public class RefHost { public int base = 1; }"));
		Map<String, byte[]> v2 = compile(Map.of(
			"redrm/RefHost.java", """
				package redrm;
				import java.util.function.IntSupplier;
				public class RefHost {
					public int base = 1;
					public IntSupplier methodRef = this::getSecond;
					public IntSupplier lambda = () -> this.second * 3;
					public int second = 100;
					private int getSecond() { return second * 2; }
				}
				"""));
		Class<?> host = new ByteLoader().define(dotted, v1.get("redrm/RefHost"));
		try {
			InitFix.transform(host, v2.get("redrm/RefHost"),
				ClassDiffUtil.diff(v1.get("redrm/RefHost"), v2.get("redrm/RefHost")));
			InitFix.PatchReport report = InitFix.getLastReport(host);
			assertEquals(InitFix.FieldStatus.ACCEPTED, report.instanceFields().get("methodRef").status(),
				"method reference initializer should be ordered against its helper read");
			assertEquals(InitFix.FieldStatus.ACCEPTED, report.instanceFields().get("lambda").status(),
				"lambda initializer should be ordered against its helper read");
			assertTrue(taskDependencies(host, "methodRef").contains("second"),
				"this::getSecond must expose its GETFIELD second dependency");
			assertTrue(taskDependencies(host, "lambda").contains("second"),
				"the lambda body must expose its GETFIELD second dependency");
		} finally {
			InitFix.afterRedefineFailed(host);
		}
	}

	@Test
	void thisEscapingExternalHelperFailsClosed() {
		String dotted = "redrm.EscapeHost";
		Map<String, byte[]> v1 = compile(Map.of(
			"redrm/EscapeHost.java", "package redrm; public class EscapeHost { public int base = 1; }"));
		Map<String, byte[]> v2 = compile(Map.of(
			"redrm/EscapeHost.java", """
				package redrm;
				public class EscapeHost {
					public int base = 1;
					public int first = EscapeHelper.read(this);
					public int second = 100;
				}
				""",
			"redrm/EscapeHelper.java", """
				package redrm;
				public class EscapeHelper {
					public static int read(EscapeHost host) { return host.second * 5; }
				}
				"""));
		Class<?> host = new ByteLoader().define(dotted, v1.get("redrm/EscapeHost"));
		RemoldAgent.bytecodeCache.put("redrm.EscapeHelper", v2.get("redrm/EscapeHelper"));
		try {
			InitFix.transform(host, v2.get("redrm/EscapeHost"),
				ClassDiffUtil.diff(v1.get("redrm/EscapeHost"), v2.get("redrm/EscapeHost")));
			InitFix.FieldDecision first = InitFix.getLastReport(host).instanceFields().get("first");
			assertEquals(InitFix.FieldStatus.ACCEPTED, first.status(),
				"a resolvable this-escaping helper must expose the host field it reads: " + first);
			assertTrue(taskDependencies(host, "first").contains("second"),
				"Helper.read(host).second must become a same-class dependency on second");
		} finally {
			RemoldAgent.bytecodeCache.remove("redrm.EscapeHelper");
			InitFix.afterRedefineFailed(host);
		}
	}

	@Test
	void nonFinalOverridableMethodFailsClosed() {
		String dotted = "redrm.ComputeHost";
		Map<String, byte[]> v1 = compile(Map.of(
			"redrm/ComputeHost.java", """
				package redrm;
				public class ComputeHost {
					public int base = 1;
					public int compute() { return 10; }
				}
				"""));
		Map<String, byte[]> v2 = compile(Map.of(
			"redrm/ComputeHost.java", """
				package redrm;
				public class ComputeHost {
					public int base = 1;
					public int first = compute();
					public int second = 100;
					public int compute() { return 10; }
				}
				"""));
		Class<?> host = new ByteLoader().define(dotted, v1.get("redrm/ComputeHost"));
		try {
			InitFix.transform(host, v2.get("redrm/ComputeHost"),
				ClassDiffUtil.diff(v1.get("redrm/ComputeHost"), v2.get("redrm/ComputeHost")));
			InitFix.FieldDecision first = InitFix.getLastReport(host).instanceFields().get("first");
			assertEquals(InitFix.FieldStatus.REJECTED, first.status(),
				"a non-final overridable method may be overridden by a subclass reading new fields: " + first);
		} finally {
			InitFix.afterRedefineFailed(host);
		}
	}

	// ==================== BUG-06/07: stale VALUE_REPLAY_APPLIED ====================

	@Test
	void analysisTimeRejectionClearsAppliedRecord() {
		System.setProperty(InitFix.VALUE_REPLAY_PROPERTY, "true");
		String dotted = "redrv.RejectHost";
		Map<String, byte[]> v1 = compile(Map.of(
			"redrv/Vec.java", "package redrv; public record Vec(int x, int y) {}",
			"redrv/RejectHost.java", "package redrv; public class RejectHost { public Vec v = new Vec(1, 2); }"));
		Map<String, byte[]> v2 = compile(Map.of(
			"redrv/Vec.java", "package redrv; public record Vec(int x, int y) { public int tag() { return 2; } }",
			"redrv/RejectHost.java", "package redrv; public class RejectHost { public Vec v = new Vec(5, 6); }"));
		byte[] oldBytes = v1.get("redrv/RejectHost");
		byte[] newBytes = v2.get("redrv/RejectHost");
		byte[] vecBytes = v2.get("redrv/Vec");
		ClassDiff diff = ClassDiffUtil.diff(oldBytes, newBytes);
		ValueTypeReplay.Field field = ValueTypeReplay.plan(diff,
			name -> "redrv/Vec".equals(name) ? vecBytes : v2.get(name), name -> false, false)
			.fields().get("v");
		assertNotNull(field, "premise: the initializer change itself is replayable");

		Class<?> host = new ByteLoader().define(dotted, oldBytes);
		InitFix.valueReplayAppliedMarkWritten(host, field);
		assertNotNull(InitFix.valueReplaySkipReason(host, field), "premise: the applied record suppresses a re-plan");
		InitFix.beginBatchBytecodeView(view(host.getClassLoader(), dotted, newBytes, "redrv.Vec", vecBytes));
		try {
			InitFix.transform(host, newBytes, diff);
			InitFix.finishBatchTransforms();
			InitFix.FieldDecision rejected = InitFix.getLastReport(host).valueReplayFields().get("v");
			assertEquals(InitFix.FieldStatus.REJECTED, rejected.status());
			assertTrue(rejected.reason().contains("CONSTRUCTED-CHANGED"), rejected.reason());
			assertNull(InitFix.valueReplaySkipReason(host, field),
				"an analysis-time rejection must drop the old applied record");
		} finally {
			InitFix.valueReplayAppliedClear(host);
			InitFix.afterRedefineFailed(host);
		}
	}

	@Test
	void reinitHandoffClearsAppliedRecord() {
		System.setProperty(InitFix.VALUE_REPLAY_PROPERTY, "true");
		String dotted = "redrv.HandoffHost";
		Map<String, byte[]> v1 = compile(Map.of(
			"redrv/Vec.java", "package redrv; public record Vec(int x, int y) {}",
			"redrv/HandoffHost.java", "package redrv; public class HandoffHost { public Vec v = new Vec(1, 2); }"));
		Map<String, byte[]> v2 = compile(Map.of(
			"redrv/Vec.java", "package redrv; public record Vec(int x, int y) {}",
			"redrv/HandoffHost.java", """
				package redrv;
				public class HandoffHost {
					@remold.annotation.RemoldReinit
					public Vec v = new Vec(3, 4);
				}
				"""));
		byte[] oldBytes = v1.get("redrv/HandoffHost");
		byte[] newBytes = v2.get("redrv/HandoffHost");
		Class<?> host = new ByteLoader().define(dotted, oldBytes);
		ValueTypeReplay.Field stale = new ValueTypeReplay.Field(
			"v", false, "Lredrv/Vec;", "old", "new", "ctor", "equals");
		InitFix.valueReplayAppliedMarkWritten(host, stale);
		assertNotNull(InitFix.valueReplaySkipReason(host, stale), "premise: the applied record is visible");
		try {
			InitFix.transform(host, newBytes, ClassDiffUtil.diff(oldBytes, newBytes));
			assertNull(InitFix.valueReplaySkipReason(host, stale),
				"handing the field to @RemoldReinit must drop the value-replay applied record");
		} finally {
			InitFix.valueReplayAppliedClear(host);
			InitFix.afterRedefineFailed(host);
		}
	}

	// ==================== helpers ====================

	private static Set<String> taskDependencies(Class<?> host, String field) {
		InitFix.PatchPlan plan = InitFix.pendingPlanForTest(host);
		assertNotNull(plan, "expected a staged patch plan");
		return plan.instanceTasks().stream().filter(t -> t.fieldName().equals(field))
			.findFirst().orElseThrow().dependencies();
	}

	private static Map<ClassLoader, Map<String, byte[]>> view(ClassLoader loader, String a, byte[] aBytes,
	                                                           String b, byte[] bBytes) {
		Map<ClassLoader, Map<String, byte[]>> view = new IdentityHashMap<>();
		Map<String, byte[]> bytes = new LinkedHashMap<>();
		bytes.put(a, aBytes);
		bytes.put(b, bBytes);
		view.put(loader, bytes);
		return view;
	}

	private static byte[] baseOnly(String internalName) {
		String internal = internalName.replace('.', '/');
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internal, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "base", "I", null, null).visitEnd();
		constructor(cw);
		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitInsn(Opcodes.ICONST_1);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, "base", "I");
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] constantField(String internalName, String field, int value) {
		String internal = internalName.replace('.', '/');
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internal, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "base", "I", null, null).visitEnd();
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, field, "I", null, null).visitEnd();
		constructor(cw);
		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitInsn(Opcodes.ICONST_1);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, "base", "I");
		pushInt(clinit, value);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, field, "I");
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] readerWithHelper(String internalName, String otherName, String otherField,
	                                       String ownField, String helper) {
		String internal = internalName.replace('.', '/');
		String other = otherName.replace('.', '/');
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internal, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "base", "I", null, null).visitEnd();
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, ownField, "I", null, null).visitEnd();
		constructor(cw);
		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitInsn(Opcodes.ICONST_1);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, "base", "I");
		clinit.visitMethodInsn(Opcodes.INVOKESTATIC, internal, helper, "()I", false);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, ownField, "I");
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();
		MethodVisitor read = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, helper, "()I", null, null);
		read.visitCode();
		read.visitFieldInsn(Opcodes.GETSTATIC, other, otherField, "I");
		read.visitInsn(Opcodes.ICONST_1);
		read.visitInsn(Opcodes.IADD);
		read.visitInsn(Opcodes.IRETURN);
		read.visitMaxs(0, 0);
		read.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void constructor(ClassWriter cw) {
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(0, 0);
		init.visitEnd();
	}

	private static void pushInt(MethodVisitor mv, int value) {
		if (value >= -1 && value <= 5) {
			mv.visitInsn(Opcodes.ICONST_0 + value);
		} else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
			mv.visitIntInsn(Opcodes.BIPUSH, value);
		} else {
			mv.visitIntInsn(Opcodes.SIPUSH, value);
		}
	}

	/** In-memory javac; returns internal class name ({@code pkg/Name}) to bytes. */
	private static Map<String, byte[]> compile(Map<String, String> sources) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		if (compiler == null) throw new IllegalStateException("tests require a full JDK (no system Java compiler)");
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
								output.put(className.replace('.', '/'), toByteArray());
							}
						};
					}
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> entry : sources.entrySet()) {
			URI uri = URI.create("string:///" + entry.getKey());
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
			StringBuilder message = new StringBuilder("fixture compilation failed:");
			for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
				message.append("\n  ").append(diagnostic.getKind()).append(' ').append(diagnostic.getMessage(null));
			}
			throw new IllegalStateException(message.toString());
		}
		return output;
	}
}
