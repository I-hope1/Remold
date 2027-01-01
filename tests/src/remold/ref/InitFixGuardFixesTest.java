package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import remold.ClassDiffUtil;
import remold.ClassDiffUtil.ClassDiff;
import remold.RemoldAgent;
import remold.annotation.RemoldReinit;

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
import java.lang.instrument.ClassDefinition;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for three {@link InitFix} guard and state-lifecycle bugs:
 * <ol>
 *   <li>Batch pre-scan ({@code valueReplayPlannedFields}) must be read-only and must not invalidate
 *       {@code VALUE_REPLAY_APPLIED} before {@code transformNow} runs (docs/initfix/14 §4).</li>
 *   <li>{@link InitFix#unextractableReinitFields} must reject multi-root-constructor fields whose
 *       initializer expressions differ, and must accept static {@code ConstantValue} fields even
 *       without a {@code <clinit>}.</li>
 *   <li>{@code supersedePending} must revoke {@code REINIT_APPLIED} for unapplied
 *       {@code @RemoldReinit} fields so the superseding round does not skip them as unchanged.</li>
 * </ol>
 */
class InitFixGuardFixesTest {

	private static final class ByteLoader extends ClassLoader {
		ByteLoader() { super(InitFixGuardFixesTest.class.getClassLoader()); }
		Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
	}

	static class ReinitHost {
		@RemoldReinit
		int x = 1;
	}

	static class StaticReinitHost {
		@RemoldReinit
		static int s = 1;
		@RemoldReinit
		static int kept = 10;
	}

	private boolean prevInitFix;
	private String prevValueReplayProp;

	@BeforeEach
	void saveAndEnable() {
		prevInitFix = RemoldAgent.INIT_FIX;
		prevValueReplayProp = System.getProperty(InitFix.VALUE_REPLAY_PROPERTY);
		RemoldAgent.INIT_FIX = true;
	}

	@AfterEach
	void restoreState() {
		InitFix.endBatchBytecodeView();
		InitFix.afterRedefineFailed(ReinitHost.class);
		InitFix.reinitAppliedClear(ReinitHost.class);
		InitFix.discardPending(StaticReinitHost.class);
		InitFix.reinitAppliedClear(StaticReinitHost.class);
		StaticReinitHost.s = 1;
		StaticReinitHost.kept = 10;
		RemoldAgent.INIT_FIX = prevInitFix;
		if (prevValueReplayProp == null) {
			System.clearProperty(InitFix.VALUE_REPLAY_PROPERTY);
		} else {
			System.setProperty(InitFix.VALUE_REPLAY_PROPERTY, prevValueReplayProp);
		}
	}

	@Test
	void batchPreScanDoesNotInvalidateAppliedValueReplayBeforeTransform() {
		System.setProperty(InitFix.VALUE_REPLAY_PROPERTY, "true");
		Map<String, byte[]> v1 = compile(Map.of(
			"guardvr/Vec.java", "package guardvr; public record Vec(int x, int y) {}",
			"guardvr/Host.java", "package guardvr; public class Host { public static Vec ORIGIN = new Vec(1, 2); }"));
		Map<String, byte[]> v2 = compile(Map.of(
			"guardvr/Vec.java", "package guardvr; public record Vec(int x, int y) {}",
			"guardvr/Host.java", "package guardvr; public class Host { public static Vec ORIGIN = new Vec(10, 20); }"));

		byte[] vecBytes = v2.get("guardvr/Vec");
		byte[] hostV1 = v1.get("guardvr/Host");
		byte[] hostV2 = v2.get("guardvr/Host");
		ByteLoader loader = new ByteLoader();
		Class<?> host = loader.define("guardvr.Host", hostV1);
		ClassDiff diff = ClassDiffUtil.diff(hostV1, hostV2);

		RemoldAgent.bytecodeCache.put("guardvr.Vec", vecBytes);
		try {
			HierarchyTreeOracle oracle = new HierarchyTreeOracle(loader, diff.newClass);
			ValueTypeReplay.DetailedPlan detailed = ValueTypeReplay.planDetailed(
				diff, oracle::classBytes, name -> false, RemoldAgent.isEnhancedHotswapEnabled());
			ValueTypeReplay.Field realField = detailed.plan().fields().get("ORIGIN");
			assertNotNull(realField,
				"premise: ValueTypeReplay must plan ORIGIN (rejected=" + detailed.plan().rejected() + ")");

			// Simulate a previously applied record with the SAME newFingerprint but a DRIFTED ctorFingerprint.
			// Per docs/initfix/14 §4, constructor/equals drift must invalidate the record WITHOUT replaying
			// in this round.
			ValueTypeReplay.Field driftedApplied = new ValueTypeReplay.Field(
				realField.name(), realField.isStatic(), realField.desc(),
				realField.oldFingerprint(), realField.newFingerprint(),
				realField.ctorFingerprint() + "-drifted", realField.equalsFingerprint());
			InitFix.valueReplayAppliedMarkWritten(host, driftedApplied);

			Map<ClassLoader, Map<String, byte[]>> view = new IdentityHashMap<>();
			view.put(loader, Map.of("guardvr.Host", hostV2));
			InitFix.beginBatchBytecodeView(view);
			InitFix.transform(host, hostV2, diff);
			InitFix.setBatchDefinitions(List.of(new ClassDefinition(host, hostV2)));
			InitFix.finishBatchTransforms();

			InitFix.PatchPlan pending = InitFix.pendingPlanForTest(host);
			assertTrue(pending == null || pending.valueReplayTasks().isEmpty(),
				"constructor fingerprint drift must not replay in the same round after batch pre-scan");
			assertNull(InitFix.valueReplaySkipReason(host, realField),
				"transformNow must still invalidate the drifted record for subsequent rounds");
		} finally {
			RemoldAgent.bytecodeCache.remove("guardvr.Vec");
			InitFix.afterRedefineFailed(host);
			InitFix.valueReplayAppliedClear(host);
		}
	}

	@Test
	void unextractableReinitFieldsRejectsDifferingRootConstructorInitializers() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "test/MultiRootDiff", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC, "x", "I", null, null).visitEnd();

		// Root constructor 1: this.x = 1
		MethodVisitor c1 = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		c1.visitCode();
		c1.visitVarInsn(Opcodes.ALOAD, 0);
		c1.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		c1.visitVarInsn(Opcodes.ALOAD, 0);
		c1.visitInsn(Opcodes.ICONST_1);
		c1.visitFieldInsn(Opcodes.PUTFIELD, "test/MultiRootDiff", "x", "I");
		c1.visitInsn(Opcodes.RETURN);
		c1.visitMaxs(0, 0);
		c1.visitEnd();

		// Root constructor 2: this.x = 2
		MethodVisitor c2 = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null);
		c2.visitCode();
		c2.visitVarInsn(Opcodes.ALOAD, 0);
		c2.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		c2.visitVarInsn(Opcodes.ALOAD, 0);
		c2.visitInsn(Opcodes.ICONST_2);
		c2.visitFieldInsn(Opcodes.PUTFIELD, "test/MultiRootDiff", "x", "I");
		c2.visitInsn(Opcodes.RETURN);
		c2.visitMaxs(0, 0);
		c2.visitEnd();
		cw.visitEnd();

		ClassNode cn = new ClassNode();
		new ClassReader(cw.toByteArray()).accept(cn, 0);

		Map<String, String> unextractable = InitFix.unextractableReinitFields(null, cn, Set.of("x"));
		assertTrue(unextractable.containsKey("x"),
			"differing initializers across root constructors must be rejected by unextractableReinitFields");
		assertTrue(unextractable.get("x").contains("different initialization expressions"),
			"unexpected reason: " + unextractable.get("x"));
	}

	@Test
	void unextractableReinitFieldsAcceptsStaticConstantValueWithoutClinit() {
		ClassNode cn = new ClassNode();
		cn.version = Opcodes.V17;
		cn.access = Opcodes.ACC_PUBLIC;
		cn.name = "test/StaticConstOnly";
		cn.superName = "java/lang/Object";
		cn.fields.add(new FieldNode(
			Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
			"CONST", "I", null, 42));
		cn.fields.add(new FieldNode(
			Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
			"RUNTIME_STATIC", "I", null, null));

		Map<String, String> constOnly = InitFix.unextractableReinitFields(null, cn, Set.of("CONST"));
		assertTrue(constOnly.isEmpty(),
			"static ConstantValue field must be extractable without <clinit>, got: " + constOnly);

		Map<String, String> mixed = InitFix.unextractableReinitFields(null, cn, Set.of("CONST", "RUNTIME_STATIC"));
		assertFalse(mixed.containsKey("CONST"), "ConstantValue field must remain accepted");
		assertEquals("no <clinit> found in class", mixed.get("RUNTIME_STATIC"));
	}

	@Test
	void supersedePendingRevokesReinitAppliedForUnappliedReinitFields() {
		String hostInternal = Type.getInternalName(ReinitHost.class);
		byte[] v1 = reinitHostBytes(hostInternal, 1, 10);
		byte[] v2 = reinitHostBytes(hostInternal, 2, 10);
		byte[] v3 = reinitHostBytes(hostInternal, 2, 20);

		// Round 1: @RemoldReinit field x changes 1 -> 2. Pending patch is created (and REINIT_APPLIED
		// is pre-recorded during emitPatch), but applyPatch is never executed.
		InitFix.transform(ReinitHost.class, v2, ClassDiffUtil.diff(v1, v2));
		assertNotNull(InitFix.pendingPlanForTest(ReinitHost.class), "premise: round 1 creates a pending patch");
		assertEquals(InitFix.FieldStatus.ACCEPTED,
			InitFix.getLastReport(ReinitHost.class).instanceFields().get("x").status());

		// Round 2: another edit arrives before round 1 is applied; x=2 is unchanged relative to v2.
		// supersedePending must revoke REINIT_APPLIED for x so round 2 does not drop the unapplied reset.
		InitFix.transform(ReinitHost.class, v3, ClassDiffUtil.diff(v2, v3));
		assertNotNull(InitFix.pendingPlanForTest(ReinitHost.class),
			"superseded unapplied @RemoldReinit field must still be scheduled in the superseding round");
		assertEquals(InitFix.FieldStatus.ACCEPTED,
			InitFix.getLastReport(ReinitHost.class).instanceFields().get("x").status());
	}

	@Test
	void afterRedefineAbortRevokesReinitAppliedForAbortedFieldsOnly() {
		assertEquals(1, StaticReinitHost.s, "ensure StaticReinitHost is initialized");
		String hostInternal = Type.getInternalName(StaticReinitHost.class);
		byte[] v1 = staticReinitHostBytes(hostInternal, 1, 10, 100);
		byte[] v2 = staticReinitHostBytes(hostInternal, 1, 11, 100);
		byte[] v3 = staticReinitHostBytes(hostInternal, 2, 11, 100);
		byte[] v4 = staticReinitHostBytes(hostInternal, 2, 11, 200);

		// Round 1: kept changes 10 -> 11 and applies cleanly.
		InitFix.transform(StaticReinitHost.class, v2, ClassDiffUtil.diff(v1, v2));
		assertNotNull(InitFix.pendingPlanForTest(StaticReinitHost.class), "premise: round 1 creates a pending patch");
		InitFix.afterRedefine(StaticReinitHost.class);
		assertEquals(11, StaticReinitHost.kept, "premise: round 1 applied kept=11");

		// Round 2: s changes 1 -> 2 while kept stays 11. Simulate an abort inside applyPatch
		// (e.g. LinkageError/ClassFormatError during hidden-class definition).
		InitFix.transform(StaticReinitHost.class, v3, ClassDiffUtil.diff(v2, v3));
		InitFix.PendingPatch pending = InitFix.PENDING.get(StaticReinitHost.class);
		assertNotNull(pending, "premise: round 2 creates a pending patch for s");
		assertEquals(InitFix.FieldStatus.ACCEPTED,
			InitFix.getLastReport(StaticReinitHost.class).staticFields().get("s").status());
		assertEquals(InitFix.FieldStatus.NOTHING_TO_PATCH,
			InitFix.getLastReport(StaticReinitHost.class).staticFields().get("kept").status());
		InitFix.PENDING.put(StaticReinitHost.class, new InitFix.PendingPatch(
			pending.plan(), new byte[] { 0x00 }, pending.createdNanos(),
			pending.twoPhase(), pending.replayOwners(), pending.expectedMembers()));

		InitFix.afterRedefine(StaticReinitHost.class);
		assertEquals(1, StaticReinitHost.s, "aborted round must not have written s");
		assertTrue(InitFix.ledgerSnapshot(StaticReinitHost.class).containsKey("s"),
			"aborted round must record s in FieldLedger");

		// Round 3: another edit arrives with s=2 and kept=11 unchanged relative to v3.
		// s must be retried (REINIT_APPLIED revoked on abort), while kept must remain skipped.
		InitFix.transform(StaticReinitHost.class, v4, ClassDiffUtil.diff(v3, v4));
		assertNotNull(InitFix.pendingPlanForTest(StaticReinitHost.class),
			"aborted @RemoldReinit field s must be rescheduled in the next round");
		assertEquals(InitFix.FieldStatus.ACCEPTED,
			InitFix.getLastReport(StaticReinitHost.class).staticFields().get("s").status());
		assertEquals(InitFix.FieldStatus.NOTHING_TO_PATCH,
			InitFix.getLastReport(StaticReinitHost.class).staticFields().get("kept").status());
	}

	@Test
	void discardPendingRevokesReinitAppliedForDroppedFieldsOnly() {
		assertReinitAppliedScopedOnTermination(InitFix::discardPending, false);
	}

	@Test
	void afterRedefineFailedRevokesReinitAppliedForFailedFieldsOnly() {
		assertReinitAppliedScopedOnTermination(InitFix::afterRedefineFailed, true);
	}

	@Test
	void cleanupStalePatchesRevokesReinitAppliedForExpiredFieldsOnly() {
		assertReinitAppliedScopedOnTermination(host -> {
			InitFix.setPendingTtlNanos(0L);
			try {
				InitFix.sweepStalePatches();
			} finally {
				InitFix.setPendingTtlNanos(TimeUnit.SECONDS.toNanos(30));
			}
		}, true);
	}

	private static void assertReinitAppliedScopedOnTermination(
		java.util.function.Consumer<Class<?>> terminatePending, boolean expectLedgerEntry) {
		assertEquals(1, StaticReinitHost.s, "ensure StaticReinitHost is initialized");
		String hostInternal = Type.getInternalName(StaticReinitHost.class);
		byte[] v1 = staticReinitHostBytes(hostInternal, 1, 10, 100);
		byte[] v2 = staticReinitHostBytes(hostInternal, 1, 11, 100);
		byte[] v3 = staticReinitHostBytes(hostInternal, 2, 11, 100);
		byte[] v4 = staticReinitHostBytes(hostInternal, 2, 11, 200);

		// Round 1: kept changes 10 -> 11 and applies cleanly.
		InitFix.transform(StaticReinitHost.class, v2, ClassDiffUtil.diff(v1, v2));
		assertNotNull(InitFix.pendingPlanForTest(StaticReinitHost.class), "premise: round 1 creates a pending patch");
		InitFix.afterRedefine(StaticReinitHost.class);
		assertEquals(11, StaticReinitHost.kept, "premise: round 1 applied kept=11");

		// Round 2: s changes 1 -> 2 while kept stays 11, then the pending patch is terminated without applying.
		InitFix.transform(StaticReinitHost.class, v3, ClassDiffUtil.diff(v2, v3));
		assertNotNull(InitFix.pendingPlanForTest(StaticReinitHost.class), "premise: round 2 creates a pending patch for s");
		terminatePending.accept(StaticReinitHost.class);
		assertNull(InitFix.pendingPlanForTest(StaticReinitHost.class), "termination must remove pending patch");
		assertEquals(expectLedgerEntry, InitFix.ledgerSnapshot(StaticReinitHost.class).containsKey("s"),
			"ledger expectation for terminated round");

		// Round 3: another edit arrives with s=2 and kept=11 unchanged relative to v3.
		// s must be retried (REINIT_APPLIED revoked), while kept must stay skipped (prior round's record preserved).
		InitFix.transform(StaticReinitHost.class, v4, ClassDiffUtil.diff(v3, v4));
		assertNotNull(InitFix.pendingPlanForTest(StaticReinitHost.class),
			"unapplied @RemoldReinit field s must be rescheduled in the next round");
		assertEquals(InitFix.FieldStatus.ACCEPTED,
			InitFix.getLastReport(StaticReinitHost.class).staticFields().get("s").status());
		assertEquals(InitFix.FieldStatus.NOTHING_TO_PATCH,
			InitFix.getLastReport(StaticReinitHost.class).staticFields().get("kept").status());
	}

	@Test
	void extraBytesConcurrentRegisterAndLookupIsThreadSafe() throws Exception {
		ByteLoader loader = new ByteLoader();
		int writers = 4;
		int readers = 4;
		int perWriter = 150;
		ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch doneWriters = new CountDownLatch(writers);
		CountDownLatch doneVerify = new CountDownLatch(readers);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		try {
			for (int w = 0; w < writers; w++) {
				final int wid = w;
				pool.submit(() -> {
					try {
						start.await();
						for (int i = 0; i < perWriter; i++) {
							int id = wid * perWriter + i;
							InitFix.registerBatchClassBytes(loader,
								Map.of("concurrent.Extra" + id, new byte[] { (byte) (id & 0x7f) }));
						}
					} catch (Throwable t) {
						failure.compareAndSet(null, t);
					} finally {
						doneWriters.countDown();
					}
				});
			}
			for (int r = 0; r < readers; r++) {
				final int rid = r;
				pool.submit(() -> {
					InitFix.beginBatchBytecodeView(Map.of());
					try {
						start.await();
						int total = writers * perWriter;
						while (doneWriters.getCount() > 0 && failure.get() == null) {
							for (int i = rid; i < total; i += readers) {
								byte[] b = InitFix.batchClassBytes(loader, "concurrent/Extra" + i);
								if (b != null && (b.length != 1 || b[0] != (byte) (i & 0x7f))) {
									throw new AssertionError("corrupted entry for Extra" + i);
								}
							}
						}
						doneWriters.await();
						for (int id = 0; id < total; id++) {
							byte[] b = InitFix.batchClassBytes(loader, "concurrent/Extra" + id);
							assertNotNull(b, "missing registered entry Extra" + id);
							assertEquals((byte) (id & 0x7f), b[0]);
						}
					} catch (Throwable t) {
						failure.compareAndSet(null, t);
					} finally {
						doneVerify.countDown();
						try {
							doneVerify.await(10, TimeUnit.SECONDS);
						} catch (InterruptedException ignored) {
							Thread.currentThread().interrupt();
						}
						InitFix.endBatchBytecodeView();
					}
				});
			}
			start.countDown();
			pool.shutdown();
			assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS), "concurrent workers timed out");
			assertNull(failure.get(), () -> "unexpected concurrent failure: " + failure.get());
		} finally {
			pool.shutdownNow();
			InitFix.clearExtraBatchBytes();
		}
	}

	private static byte[] staticReinitHostBytes(String hostInternal, int sValue, int keptValue, int marker) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, hostInternal, null, "java/lang/Object", null);

		FieldVisitor fs = cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "s", "I", null, null);
		fs.visitAnnotation(Type.getDescriptor(RemoldReinit.class), true).visitEnd();
		fs.visitEnd();

		FieldVisitor fk = cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "kept", "I", null, null);
		fk.visitAnnotation(Type.getDescriptor(RemoldReinit.class), true).visitEnd();
		fk.visitEnd();

		MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		clinit.visitIntInsn(Opcodes.BIPUSH, sValue);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, hostInternal, "s", "I");
		clinit.visitIntInsn(Opcodes.BIPUSH, keptValue);
		clinit.visitFieldInsn(Opcodes.PUTSTATIC, hostInternal, "kept", "I");
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "marker", "()I", null, null);
		mv.visitCode();
		mv.visitIntInsn(Opcodes.SIPUSH, marker);
		mv.visitInsn(Opcodes.IRETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] reinitHostBytes(String hostInternal, int initValue, int marker) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, hostInternal, null, "java/lang/Object", null);

		FieldVisitor fv = cw.visitField(Opcodes.ACC_PUBLIC, "x", "I", null, null);
		AnnotationVisitor av = fv.visitAnnotation(Type.getDescriptor(RemoldReinit.class), true);
		av.visitEnd();
		fv.visitEnd();

		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitIntInsn(Opcodes.BIPUSH, initValue);
		ctor.visitFieldInsn(Opcodes.PUTFIELD, hostInternal, "x", "I");
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(0, 0);
		ctor.visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "marker", "()I", null, null);
		mv.visitCode();
		mv.visitIntInsn(Opcodes.BIPUSH, marker);
		mv.visitInsn(Opcodes.IRETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Map<String, byte[]> compile(Map<String, String> sources) {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertNotNull(compiler, "JDK compiler must be available in test runtime");
		DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
		Map<String, ByteArrayOutputStream> outputs = new LinkedHashMap<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(Location location, String className,
			                                           JavaFileObject.Kind kind, FileObject sibling) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				outputs.put(className.replace('.', '/'), out);
				return new SimpleJavaFileObject(
					URI.create("mem:///" + className.replace('.', '/') + kind.extension), kind) {
					@Override
					public OutputStream openOutputStream() {
						return out;
					}
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> entry : sources.entrySet()) {
			units.add(new SimpleJavaFileObject(URI.create("string:///" + entry.getKey()), JavaFileObject.Kind.SOURCE) {
				@Override
				public CharSequence getCharContent(boolean ignoreEncodingErrors) {
					return entry.getValue();
				}
			});
		}
		boolean ok = Boolean.TRUE.equals(compiler.getTask(null, fm, diagnostics, List.of(), null, units).call());
		try {
			fm.close();
		} catch (IOException ignored) {
		}
		if (!ok) {
			StringBuilder sb = new StringBuilder("compilation failed:");
			for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
				sb.append('\n').append(d);
			}
			throw new AssertionError(sb.toString());
		}
		Map<String, byte[]> result = new LinkedHashMap<>();
		for (Map.Entry<String, ByteArrayOutputStream> entry : outputs.entrySet()) {
			result.put(entry.getKey(), entry.getValue().toByteArray());
		}
		return result;
	}
}
