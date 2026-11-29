package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InnerClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import remold.ClassDiffUtil.ClassDiff;
import remold.annotation.OnReload;
import remold.ref.InitFix;
import remold.ref.RemovedMemberReaders.RemovedMember;
import remold.ref.StageBInstanceCache;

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
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the Astra red-team batch on the bytecode-alignment, layout/member-gate and
 * runtime-lifecycle seams. Each test pins a failure that used to be silent (or a permanent stall), so it
 * fails if the corresponding guard is removed.
 */
class RedteamRuntimeBytecodeRegressionTest {

	// ------------------------------------------------------------------------------------------------
	// Fixtures / helpers
	// ------------------------------------------------------------------------------------------------

	private static Map<String, byte[]> compile(Map<String, String> sources, String... options) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		StandardJavaFileManager std = compiler.getStandardFileManager(null, null, null);
		Map<String, byte[]> out = new LinkedHashMap<>();
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		JavaFileManager memory = new ForwardingJavaFileManager<StandardJavaFileManager>(std) {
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
		List<String> args = new ArrayList<>();
		args.add("-proc:none");
		args.add("-nowarn");
		if (options != null) args.addAll(java.util.Arrays.asList(options));
		boolean ok = Boolean.TRUE.equals(compiler.getTask(null, memory, diagnostics, args, null, units).call());
		if (!ok) {
			StringBuilder sb = new StringBuilder("compile failed:");
			for (var d : diagnostics.getDiagnostics()) sb.append("\n  ").append(d.getMessage(null));
			throw new IllegalStateException(sb.toString());
		}
		return out;
	}

	private static ClassNode parse(byte[] bytes) {
		ClassNode cn = new ClassNode();
		new ClassReader(bytes).accept(cn, 0);
		return cn;
	}

	private static MethodNode method(ClassNode cn, String name) {
		for (MethodNode mn : cn.methods) if (mn.name.equals(name)) return mn;
		return null;
	}

	private static boolean referencesField(MethodNode mn, String field) {
		if (mn == null) return false;
		for (AbstractInsnNode insn : mn.instructions) {
			if (insn instanceof FieldInsnNode f && f.name.equals(field)) return true;
		}
		return false;
	}

	private static boolean hasIntConstant(MethodNode mn, int value) {
		if (mn == null) return false;
		for (AbstractInsnNode insn : mn.instructions) {
			int op = insn.getOpcode();
			if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5 && (op - Opcodes.ICONST_0) == value) return true;
			if (insn instanceof org.objectweb.asm.tree.IntInsnNode ii && ii.operand == value) return true;
			if (insn instanceof LdcInsnNode ldc && Integer.valueOf(value).equals(ldc.cst)) return true;
		}
		return false;
	}

	private static boolean selfCallTo(MethodNode mn, String prefix) {
		if (mn == null) return false;
		for (AbstractInsnNode insn : mn.instructions) {
			if (insn instanceof MethodInsnNode mi && mi.name.startsWith(prefix)) return true;
		}
		return false;
	}

	private static byte[] classBytes(String name, int access, String superName, String[] itfs,
	                                 String nestHost, String[] nestMembers) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V11, access, name, null, superName, itfs);
		if (nestHost != null) cw.visitNestHost(nestHost);
		if (nestMembers != null) {
			for (String m : nestMembers) cw.visitNestMember(m);
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	// ------------------------------------------------------------------------------------------------
	// Issue #89: isomorphic lambda source-order swap must not be silent.
	// ------------------------------------------------------------------------------------------------

	private static String hub2(String first, String second) {
		return """
			package p;
			import java.util.*;
			import java.util.function.*;
			public class Hub2 {
			    private final String prefix;
			    public Hub2(String p) { this.prefix = p; }
			    public void build(List<Supplier<String>> listeners) {
			        listeners.add(() -> prefix + "%s");
			        listeners.add(() -> prefix + "%s");
			    }
			}
			""".formatted(first, second);
	}

	@Test
	void isomorphicLambdaSourceOrderSwapEmitsPositionalWarn() {
		Map<String, byte[]> v1 = compile(Map.of("p.Hub2", hub2(":A", ":B")), "-g");
		Map<String, byte[]> v2 = compile(Map.of("p.Hub2", hub2(":B2", ":A2")), "-g");

		LambdaAligner.TEST_EVENTS.clear();
		byte[] aligned = LambdaAligner.align(v1.get("p.Hub2"), v2.get("p.Hub2"));
		assertNotNull(aligned);

		boolean warned = false;
		for (LambdaAligner.AlignmentEvent e : LambdaAligner.TEST_EVENTS) {
			if ("POS_MISMATCH".equals(e.kind) || "BODY_MISMATCH".equals(e.kind)) {
				if (e.oldName != null && e.oldName.startsWith("lambda$build$")) warned = true;
			}
		}
		assertTrue(warned, "an isomorphic same-host lambda swap must be loud, events=" + LambdaAligner.TEST_EVENTS);
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-09: cross-method hijack on instance<->static flip.
	// ------------------------------------------------------------------------------------------------

	private static String crossHijack(String makeA, String makeB) {
		return """
			package probe;
			import java.util.function.IntSupplier;
			public class CrossHijackFlipHost {
			    public int x = 50;
			    public IntSupplier makeA(int a) { return () -> %s; }
			    public IntSupplier makeB(int k) { return () -> %s; }
			}
			""".formatted(makeA, makeB);
	}

	@Test
	void crossMethodFingerprintMatchMustNotStealAnotherHostMethodLambda() {
		byte[] v1 = compile(Map.of("probe.CrossHijackFlipHost",
			crossHijack("this.x + a", "k + 1")), "-g").get("probe.CrossHijackFlipHost");
		byte[] v2 = compile(Map.of("probe.CrossHijackFlipHost",
			crossHijack("a + 100", "this.x + k")), "-g").get("probe.CrossHijackFlipHost");
		byte[] v3 = compile(Map.of("probe.CrossHijackFlipHost",
			crossHijack("a + 100", "this.x + k + 9000")), "-g").get("probe.CrossHijackFlipHost");

		byte[] r1 = LambdaAligner.align(v1, v2);
		byte[] r2 = LambdaAligner.align(r1, v3);

		MethodNode oldA1 = method(parse(r1), "lambda$makeA$0");
		assertNotNull(oldA1, "the old makeA slot must still exist (as a bridge or its own body)");
		assertFalse(referencesField(oldA1, "x"),
			"makeA's old slot must not inherit makeB's `this.x` body");
		assertFalse(hasIntConstant(oldA1, 9000), "makeA's old slot must not receive makeB's edited body");
		assertFalse(selfCallTo(oldA1, "lambda$makeB"),
			"makeA's bridge must forward to makeA, never to a makeB synthetic method");

		MethodNode oldA2 = method(parse(r2), "lambda$makeA$0");
		assertNotNull(oldA2, "round 2 must keep the old makeA slot alive");
		assertFalse(referencesField(oldA2, "x"), "makeA must not be hijacked by makeB in round 2");
		assertFalse(hasIntConstant(oldA2, 9000), "makeA must not execute makeB's +9000 body");
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-10: default/concrete -> abstract is a removed implementation.
	// ------------------------------------------------------------------------------------------------

	private static MethodNode ifaceMethod(boolean abstractMethod) {
		int access = Opcodes.ACC_PUBLIC | (abstractMethod ? Opcodes.ACC_ABSTRACT : 0);
		return new MethodNode(access, "greet", "()Ljava/lang/String;", null, null);
	}

	private static ClassNode ifaceNode(MethodNode m) {
		ClassNode cn = new ClassNode();
		cn.name = "p/I";
		cn.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT;
		cn.superName = "java/lang/Object";
		cn.methods = new ArrayList<>();
		cn.methods.add(m);
		return cn;
	}

	@Test
	void defaultToAbstractIsReportedAsRemovedMethod() {
		List<RemovedMember> removed = RemovedMemberScanner.removedMembers(
			ifaceNode(ifaceMethod(false)), ifaceNode(ifaceMethod(true)));
		assertEquals(1, removed.size(), "default -> abstract removes the only implementation");
		assertEquals("greet", removed.get(0).name());
		assertFalse(removed.get(0).isField());
	}

	@Test
	void concreteToConcreteSurvives() {
		assertTrue(RemovedMemberScanner.removedMembers(
			ifaceNode(ifaceMethod(false)), ifaceNode(ifaceMethod(false))).isEmpty(),
			"unchanged concrete methods are survivors, not removals");
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-11: LocalClassGuard must count unloaded siblings from the host's InnerClasses.
	// ------------------------------------------------------------------------------------------------

	@Test
	void unloadedLocalSiblingsAreCountedFromHostInnerClasses() {
		ClassNode host = new ClassNode();
		host.name = "p/Host";
		host.innerClasses = new ArrayList<>();
		host.innerClasses.add(new InnerClassNode("p/Host$1Local", null, "Local", 0));
		host.innerClasses.add(new InnerClassNode("p/Host$2Local", null, "Local", 0));
		host.innerClasses.add(new InnerClassNode("p/Host$Inner", "p/Host", "Inner", 0));
		host.innerClasses.add(new InnerClassNode("p/Host$1", null, null, 0));

		List<ClassNode> siblings = LocalClassGuard.localSiblingsInHost(host, "p/Host");
		assertEquals(2, siblings.size(), "both local siblings (loaded or not) must be visible: " + siblings);
	}

	@Test
	void unloadedSiblingShrinkTwoToOneIsRejected() {
		ClassNode host = new ClassNode();
		host.name = "p/Host";
		host.innerClasses = new ArrayList<>();
		host.innerClasses.add(new InnerClassNode("p/Host$1Local", null, "Local", 0));
		host.innerClasses.add(new InnerClassNode("p/Host$2Local", null, "Local", 0));

		List<ClassNode> oldClasses = LocalClassGuard.localSiblingsInHost(host, "p/Host");
		ClassNode newLocal = new ClassNode();
		newLocal.name = "p/Host$1Local";
		newLocal.outerClass = "p/Host";
		newLocal.innerClasses = new ArrayList<>();
		newLocal.innerClasses.add(new InnerClassNode("p/Host$1Local", null, "Local", 0));

		LocalClassGuard.Decision d = LocalClassGuard.decide(oldClasses, List.of(newLocal),
			LocalClassGuard.MODE_REJECT, Set.of("p.Host", "p.Host$1Local"));
		assertEquals(LocalClassGuard.Action.REJECT, d.action(),
			"deleting one of two same-named locals must reject: " + d.collisions());
		assertEquals(2, d.collisions().get(0).oldCount);
		assertEquals(1, d.collisions().get(0).newCount);
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-18: unionNestMembers must prune pre-rename disk names.
	// ------------------------------------------------------------------------------------------------

	@Test
	void nestMembersPruneRenamedAwayNames() {
		byte[] host = classBytes("p/Host", Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
			"java/lang/Object", null, null,
			new String[]{"p/Host$3$2", "p/Host$3$2$1", "p/Host$3$1", "p/Host$1$1"});
		byte[] member = classBytes("p/Host$1$1", Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
			"java/lang/Object", null, "p/Host", null);

		Map<String, byte[]> batch = new LinkedHashMap<>();
		batch.put("p.Host", host);
		batch.put("p.Host$1$1", member);

		BatchHotswapExecutor.refreshTopLevelNestMembers(batch, Set.of(), null,
			Set.of("p/Host$3$2", "p/Host$3$2$1", "p/Host$3$1"));

		List<String> members = parse(batch.get("p.Host")).nestMembers;
		assertTrue(members.contains("p/Host$1$1"), "the live aligned member stays: " + members);
		assertFalse(members.contains("p/Host$3$2"), "pre-rename disk name must be pruned: " + members);
		assertFalse(members.contains("p/Host$3$2$1"), "pre-rename disk name must be pruned: " + members);
		assertFalse(members.contains("p/Host$3$1"), "pre-rename disk name must be pruned: " + members);
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-12 / BUG-14: never-initialized vs <clinit> in flight.
	// ------------------------------------------------------------------------------------------------

	static final CountDownLatch IN_FLIGHT_ENTERED = new CountDownLatch(1);
	static final CountDownLatch IN_FLIGHT_RELEASE = new CountDownLatch(1);

	public static class InFlightHost {
		static {
			IN_FLIGHT_ENTERED.countDown();
			try {
				IN_FLIGHT_RELEASE.await(30, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		}
	}

	public static class NeverInitializedHost {
		static final int VALUE = 1;
	}

	@Test
	void initInFlightDistinguishesNeverInitializedFromRunningClinit() throws Exception {
		Class<?> never = Class.forName(NeverInitializedHost.class.getName(), false,
			NeverInitializedHost.class.getClassLoader());
		assertFalse(InitFix.isInitialized(never), "never-initialized must not read as initialized");
		assertFalse(InitFix.isInitializationInFlight(never),
			"never-initialized is safe to redefine; it must not be mistaken for in-flight");

		Class<?> inFlight = Class.forName(InFlightHost.class.getName(), false,
			InFlightHost.class.getClassLoader());
		assertFalse(InitFix.isInitializationInFlight(inFlight), "clinit has not started yet");

		Thread starter = new Thread(() -> {
			try {
				Class.forName(InFlightHost.class.getName(), true, InFlightHost.class.getClassLoader());
			} catch (Throwable ignored) {
			}
		}, "redteam-clinit-starter");
		starter.setDaemon(true);
		starter.start();
		assertTrue(IN_FLIGHT_ENTERED.await(10, TimeUnit.SECONDS), "fixture clinit did not start");
		try {
			assertFalse(InitFix.isInitialized(inFlight), "in-flight class is not initialized yet");
			assertTrue(InitFix.isInitializationInFlight(inFlight),
				"an actually running <clinit> must be detected so the class is withheld");
		} finally {
			IN_FLIGHT_RELEASE.countDown();
			starter.join(10_000);
		}
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-15 / BUG-17: @OnReload on uninitialized classes, dedup and inheritance.
	// ------------------------------------------------------------------------------------------------

	static final AtomicInteger STATIC_CALLS = new AtomicInteger();
	static final AtomicInteger UNINIT_CLINIT_RUNS = new AtomicInteger();

	public static class UninitStaticHost {
		static {
			UNINIT_CLINIT_RUNS.incrementAndGet();
		}

		@OnReload
		public static void onReload() {
			STATIC_CALLS.incrementAndGet();
		}
	}

	static final AtomicInteger OVERRIDE_CALLS = new AtomicInteger();

	public static class ReloadParent {
		@OnReload
		public void onReload() {
			OVERRIDE_CALLS.incrementAndGet();
		}
	}

	public static class ReloadChild extends ReloadParent {
		@Override
		@OnReload
		public void onReload() {
			OVERRIDE_CALLS.incrementAndGet();
		}
	}

	static final AtomicInteger INHERITED_CALLS = new AtomicInteger();

	public static class InheritParent {
		@OnReload
		public void onReload() {
			INHERITED_CALLS.incrementAndGet();
		}
	}

	public static class InheritChild extends InheritParent {
	}

	@Test
	void staticOnReloadIsNotInvokedOnAnUninitializedClass() throws Exception {
		STATIC_CALLS.set(0);
		UNINIT_CLINIT_RUNS.set(0);
		Class<?> clazz = Class.forName(UninitStaticHost.class.getName(), false,
			UninitStaticHost.class.getClassLoader());
		BatchHotswapExecutor.resetReloadInvocationStateForTest();

		BatchHotswapExecutor.processAnnotationsInternal(clazz);
		assertEquals(0, STATIC_CALLS.get(), "static @OnReload must not force <clinit> on an uninitialized class");
		assertEquals(0, UNINIT_CLINIT_RUNS.get(), "<clinit> must still not have run");

		Class.forName(UninitStaticHost.class.getName(), true, UninitStaticHost.class.getClassLoader());
		BatchHotswapExecutor.resetReloadInvocationStateForTest();
		BatchHotswapExecutor.processAnnotationsInternal(clazz);
		assertEquals(1, STATIC_CALLS.get(), "after initialization the callback must run normally");
	}

	@Test
	void overriddenInstanceOnReloadRunsAtMostOnceAcrossParentAndChildPasses() {
		OVERRIDE_CALLS.set(0);
		ReloadChild child = new ReloadChild();
		Object[] parentCache = new Object[]{child};
		Object[] childCache = new Object[]{child};
		StageBInstanceCache.put(ReloadParent.class, parentCache);
		StageBInstanceCache.put(ReloadChild.class, childCache);
		BatchHotswapExecutor.resetReloadInvocationStateForTest();
		try {
			BatchHotswapExecutor.processAnnotationsInternal(ReloadParent.class);
			BatchHotswapExecutor.processAnnotationsInternal(ReloadChild.class);
		} finally {
			StageBInstanceCache.clear();
		}
		assertEquals(1, OVERRIDE_CALLS.get(),
			"the same overriding @OnReload must not run twice on one instance");
	}

	@Test
	void inheritedOnReloadRunsWhenOnlyTheChildReloads() {
		INHERITED_CALLS.set(0);
		InheritChild child = new InheritChild();
		Object[] cache = new Object[]{child};
		StageBInstanceCache.put(InheritChild.class, cache);
		BatchHotswapExecutor.resetReloadInvocationStateForTest();
		try {
			BatchHotswapExecutor.processAnnotationsInternal(InheritChild.class);
		} finally {
			StageBInstanceCache.clear();
		}
		assertEquals(1, INHERITED_CALLS.get(),
			"a child that inherits @OnReload without redeclaring it must still receive the callback");
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-16: retryCandidates pruning for restart-only failures.
	// ------------------------------------------------------------------------------------------------

	@Test
	void pruneRetryCandidatesRemovesOnlyTheDroppedClasses() {
		Map<String, Path> retry = new LinkedHashMap<>();
		retry.put("p.A", Path.of("A.class"));
		retry.put("p.B", Path.of("B.class"));
		BatchHotswapExecutor.pruneRetryCandidates(retry, "p.A", null);
		assertFalse(retry.containsKey("p.A"), "a restart-only class must leave the retry queue");
		assertTrue(retry.containsKey("p.B"), "unrelated failures must stay requeued");
	}

	// ------------------------------------------------------------------------------------------------
	// BUG-13: class <-> interface kind flip must be rejected in every mode.
	// ------------------------------------------------------------------------------------------------

	@Test
	void classToInterfaceIsAKindChangeAndIsAlwaysRejected() {
		byte[] cls = classBytes("p/K", Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
			"java/lang/Object", null, null, null);
		byte[] itf = classBytes("p/K", Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
			"java/lang/Object", null, null, null);

		ClassDiff diff = ClassDiffUtil.diff(cls, itf);
		assertTrue(diff.kindChanged, "class -> interface must be flagged as a kind change");
		assertTrue(ClassDiffUtil.mustRejectHierarchyChange(diff, true),
			"enhanced redefinition must not allow a class/interface flip");
		assertTrue(ClassDiffUtil.mustRejectHierarchyChange(diff, false));
	}

	@Test
	void plainInterfaceAdditionsAreStillAllowedWhenEnhanced() {
		byte[] v1 = classBytes("p/K", Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
			"java/lang/Object", null, null, null);
		byte[] v2 = classBytes("p/K", Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
			"java/lang/Object", new String[]{"java/lang/Runnable"}, null, null);

		ClassDiff diff = ClassDiffUtil.diff(v1, v2);
		assertFalse(diff.kindChanged);
		assertFalse(ClassDiffUtil.mustRejectHierarchyChange(diff, true),
			"interface-table changes remain allowed under enhanced redefinition");
	}
}
