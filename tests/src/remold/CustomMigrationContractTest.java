package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.FailureSeverity;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
import remold.offset.LayoutPredictor;
import remold.ref.migration.CrossLoaderConflictGate;
import remold.ref.migration.HotSwapCircuitBreaker;
import remold.ref.migration.MigrationBinder;
import remold.ref.migration.SchemaFingerprint;
import remold.ref.migration.StageAMigrationSkeleton;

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
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-JVM contract tests for Custom Migration API, SchemaFingerprint, StageAMigrationSkeleton,
 * MigrationBinder, and RemoldMigrations weak-key lifecycle (Invariant 2/3).
 */
class CustomMigrationContractTest {

	@Test
	void schemaFingerprintInvariantToMethodBodyAndFieldOrder() throws Exception {
		byte[] a = compile("test.fp.Sample", """
			package test.fp;
			public class Sample {
				int alpha;
				String beta;
				public int compute() { return alpha + 1; }
			}
			""");
		byte[] bReorderedAndBodyChanged = compile("test.fp.Sample", """
			package test.fp;
			public class Sample {
				String beta;
				int alpha;
				public int compute() { return alpha * 42 + (beta == null ? 0 : beta.length()); }
			}
			""");
		byte[] cAddedField = compile("test.fp.Sample", """
			package test.fp;
			public class Sample {
				int alpha;
				String beta;
				long gamma;
			}
			""");
		byte[] dFinalChanged = compile("test.fp.Sample", """
			package test.fp;
			public class Sample {
				final int alpha = 1;
				String beta;
			}
			""");

		String fpA = SchemaFingerprint.compute(a);
		String fpB = SchemaFingerprint.compute(bReorderedAndBodyChanged);
		String fpC = SchemaFingerprint.compute(cAddedField);
		String fpD = SchemaFingerprint.compute(dFinalChanged);

		assertEquals(64, fpA.length(), "SHA-256 hex length must be 64");
		assertEquals(fpA, fpB, "Method body edit and field reorder must not change SchemaFingerprint");
		assertNotEquals(fpA, fpC, "Adding an instance field must change SchemaFingerprint");
		assertNotEquals(fpA, fpD, "Changing final modifier must change SchemaFingerprint");
	}

	@Test
	void stageAMigrationSkeletonInjectsMarkerOnlyInRootConstructors() throws Exception {
		byte[] v1 = compile("test.skel.Box", """
			package test.skel;
			public class Box {
				int x;
				String oldTag;
				public Box(int x) { this.x = x; this.oldTag = "v1"; }
				public Box() { this(0); }
			}
			""");
		byte[] v2 = compile("test.skel.Box", """
			package test.skel;
			public class Box {
				int x;
				long derived;
				public Box(int x) { this.x = x; this.derived = x * 10L; }
				public Box() { this(0); }
			}
			""");

		byte[] stageA = StageAMigrationSkeleton.build(v1, v2);
		ClassNode cn = new ClassNode();
		new ClassReader(stageA).accept(cn, 0);

		String expectedMarker = StageAMigrationSkeleton.markerFieldName("test/skel/Box");
		boolean hasOldTag = false;
		boolean hasDerived = false;
		boolean hasMarker = false;
		for (FieldNode f : cn.fields) {
			if ("oldTag".equals(f.name)) hasOldTag = true;
			if ("derived".equals(f.name)) hasDerived = true;
			if (expectedMarker.equals(f.name) && "I".equals(f.desc)) {
				hasMarker = (f.access & Opcodes.ACC_SYNTHETIC) != 0;
			}
		}
		assertTrue(hasOldTag, "Stage A must retain old field oldTag");
		assertTrue(hasDerived, "Stage A must include new field derived");
		assertTrue(hasMarker, "Stage A must inject per-class synthetic int marker field " + expectedMarker);

		int rootWrites = 0;
		int delegatingWrites = 0;
		boolean markerBeforeDerivedWrite = false;
		for (MethodNode mn : cn.methods) {
			if (!"<init>".equals(mn.name)) continue;
			int writes = countMarkerPutfields(mn, expectedMarker);
			if ("(I)V".equals(mn.desc)) {
				rootWrites = writes;
				markerBeforeDerivedWrite = markerPutPrecedesFieldPut(mn, expectedMarker, "derived");
			}
			if ("()V".equals(mn.desc)) delegatingWrites = writes;
		}
		assertEquals(1, rootWrites, "Root constructor must write marker once immediately after super()");
		assertTrue(markerBeforeDerivedWrite, "Marker write must precede constructor body field assignments");
		assertEquals(0, delegatingWrites, "Delegating this(...) constructor must not write marker");

		// V2 bytes themselves must NOT carry any temporary marker field.
		ClassNode v2Cn = new ClassNode();
		new ClassReader(v2).accept(v2Cn, 0);
		for (FieldNode f : v2Cn.fields) {
			assertFalse(StageAMigrationSkeleton.isMigrationMarkerField(f.name));
		}
	}

	@Test
	void perClassMarkerFieldsNeverCollideAcrossHierarchyAndCrossLoaderGateCoversSubclasses() throws Exception {
		assertNotEquals(
			StageAMigrationSkeleton.markerFieldName("pkg/Base"),
			StageAMigrationSkeleton.markerFieldName("pkg/Child"),
			"Parent and child Stage A marker field names must be isolated (CM-X31)"
		);

		Map<String, byte[]> compiled = compileAll(Map.of(
			"test.clgate.Base", "package test.clgate; public class Base { int a; }",
			"test.clgate.Sub", "package test.clgate; public class Sub extends Base { int b; }"
		));
		ClassLoader loader1 = new ClassLoader(getClass().getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				byte[] b = compiled.get(name);
				if (b != null) return defineClass(name, b, 0, b.length);
				return super.findClass(name);
			}
		};
		ClassLoader loader2 = new ClassLoader(getClass().getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				byte[] b = compiled.get(name);
				if (b != null) return defineClass(name, b, 0, b.length);
				return super.findClass(name);
			}
		};
		Class<?> base1 = Class.forName("test.clgate.Base", false, loader1);
		Class<?> sub1 = Class.forName("test.clgate.Sub", false, loader1);
		Class<?> sub2 = Class.forName("test.clgate.Sub", false, loader2);

		// Subclass collision ONLY (base2 not in array): redefining base1 must STILL be rejected because sub1 collides with sub2!
		CrossLoaderConflictGate.Conflict viaSub =
			CrossLoaderConflictGate.findConflict(base1, new Class<?>[] { base1, sub1, sub2 });
		assertNotNull(viaSub, "CrossLoaderConflictGate must cover loaded subclasses of targetClass");
		assertTrue(viaSub.viaSubclass(), "Conflict must report viaSubclass=true");
		assertEquals("test.clgate.Sub", viaSub.affectedClassName());

		// No collision when only loader1's classes are present.
		assertNull(CrossLoaderConflictGate.findConflict(base1, new Class<?>[] { base1, sub1 }));

		// Verify strict severity classification on fatal vs recoverable statuses.
		assertEquals(FailureSeverity.FATAL_GLOBAL_TRIP, Status.FATAL_JVM_INTERNAL.defaultSeverity());
		assertEquals(FailureSeverity.FATAL_GLOBAL_TRIP, Status.FATAL_DICTIONARY_POISONED.defaultSeverity());
		assertEquals(FailureSeverity.FATAL_GLOBAL_TRIP, Status.REJECTED_GLOBAL_CIRCUIT_OPEN.defaultSeverity());
		assertEquals(FailureSeverity.SAFE_REJECT, Status.REJECTED_CROSS_LOADER_CONFLICT.defaultSeverity());
		assertEquals(FailureSeverity.RECOVERABLE, Status.ABORTED_EXECUTION.defaultSeverity());

		// Verify HotSwapCircuitBreaker preserves first trip root cause and resets cleanly for tests.
		HotSwapCircuitBreaker.resetForTesting();
		assertFalse(HotSwapCircuitBreaker.isTripped());
		HotSwapCircuitBreaker.trip(Status.FATAL_JVM_INTERNAL, "first");
		HotSwapCircuitBreaker.trip(Status.FATAL_DICTIONARY_POISONED, "second");
		assertTrue(HotSwapCircuitBreaker.isTripped());
		assertEquals(Status.FATAL_JVM_INTERNAL, HotSwapCircuitBreaker.state().causeStatus());
		HotSwapCircuitBreaker.resetForTesting();
		assertFalse(HotSwapCircuitBreaker.isTripped());

		// Verify Compact Object Headers (JBR-10785) JVM arg detection respects last-wins flag order.
		assertNull(CrossLoaderConflictGate.detectCompactObjectHeadersRisk(List.of("-Xmx1g")));
		assertNotNull(CrossLoaderConflictGate.detectCompactObjectHeadersRisk(
			List.of("-Xmx1g", "-XX:+UseCompactObjectHeaders")));
		assertNull(CrossLoaderConflictGate.detectCompactObjectHeadersRisk(
			List.of("-XX:+UseCompactObjectHeaders", "-XX:-UseCompactObjectHeaders")));
		assertEquals(FailureSeverity.SAFE_REJECT, Status.REJECTED_UNSUPPORTED_JVM_OPTION.defaultSeverity());
	}

	@Test
	void binderDetectsInlineCycleAndConflictingBindings() throws Exception {
		byte[] v1 = compile("test.bind.Cyclic", """
			package test.bind;
			public class Cyclic {
				int a;
			}
			""");
		byte[] v2Cyclic = compile("test.bind.Cyclic", """
			package test.bind;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Cyclic {
				int a;
				long b;
				private long leakTarget() { return this.b; }
				@RemoldMigration(reads = { "a:I" }, writes = { "b:J" })
				private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
					Cyclic tmp = new Cyclic();
					long v = tmp.leakTarget();
					return MigrationResult.builder().setLong("b", old.getInt("a") + v).build();
				}
			}
			""");

		MigrationBinder.BindResult cycleRes = MigrationBinder.resolve(
			getClass().getClassLoader(), "test.bind.Cyclic", v1, v2Cyclic, null
		);
		assertEquals(MigrationBinder.OutcomeKind.INVALID_BINDING, cycleRes.kind());
		assertTrue(cycleRes.reason().contains("cycle"), "Reason must mention cycle: " + cycleRes.reason());

		byte[] v2Clean = compile("test.bind.Clean", """
			package test.bind;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Clean {
				int a;
				long b;
				@RemoldMigration(reads = { "a:I" }, writes = { "b:J" })
				private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
					return MigrationResult.builder().setLong("b", old.getInt("a") * 2L).build();
				}
			}
			""");
		byte[] v1Clean = compile("test.bind.Clean", """
			package test.bind;
			public class Clean {
				int a;
			}
			""");
		ClassLoader ephemeral = new ClassLoader(getClass().getClassLoader()) { };
		String fromFp = SchemaFingerprint.compute(v1Clean);
		String toFp = SchemaFingerprint.compute(v2Clean);
		try (MigrationHandle ignored = RemoldMigrations.register(
			ephemeral, "test.bind.Clean", MigrationKey.of(fromFp, toFp),
			(old, ctx) -> MigrationResult.builder().setLong("b", 1L).build()
		)) {
			MigrationBinder.BindResult conflict = MigrationBinder.resolve(
				ephemeral, "test.bind.Clean", v1Clean, v2Clean, null
			);
			assertEquals(MigrationBinder.OutcomeKind.CONFLICTING_BINDINGS, conflict.kind(),
				"Simultaneous inline + programmatic match must fail-closed");
		}
	}

	@Test
	void registryUsesWeakKeysAndUnregistersCleanly() {
		assertThrows(IllegalArgumentException.class, () ->
			RemoldMigrations.register(null, "com/example/SlashName", MigrationKey.of("a", "b"),
				(o, c) -> MigrationResult.empty()),
			"Internal slash names must be rejected by binary-name contract");

		ClassLoader loader = new ClassLoader(getClass().getClassLoader()) { };
		MigrationHandle handle = RemoldMigrations.register(
			loader, "test.weak.Target", MigrationKey.of("fp1", "fp2"),
			(old, ctx) -> MigrationResult.empty()
		);
		assertEquals(1, RemoldMigrations.lookup(loader, "test.weak.Target").size());
		assertTrue(handle.isActive());
		handle.close();
		assertFalse(handle.isActive());
		assertEquals(0, RemoldMigrations.lookup(loader, "test.weak.Target").size());

		// Weak-key GC reclamation check (Invariant 2).
		ClassLoader gcLoader = new ClassLoader(getClass().getClassLoader()) { };
		RemoldMigrations.register(
			gcLoader, "test.weak.Collectable", MigrationKey.of("fp1", "fp2"),
			(old, ctx) -> MigrationResult.empty()
		);
		WeakReference<ClassLoader> ref = new WeakReference<>(gcLoader);
		gcLoader = null;
		for (int i = 0; i < 20 && ref.get() != null; i++) {
			System.gc();
			try { Thread.sleep(15); } catch (InterruptedException ignored) { }
		}
		assertNull(ref.get(), "RemoldMigrations must not retain strong reference to ClassLoader");
	}

	@Test
	void migrationReportHoldsNoClassOrClassLoaderReferences() {
		for (Field f : MigrationReport.class.getDeclaredFields()) {
			Class<?> t = f.getType();
			assertNotEquals(Class.class, t, "MigrationReport must not hold Class<?>");
			assertNotEquals(ClassLoader.class, t, "MigrationReport must not hold ClassLoader");
			assertNotEquals(Object.class, t, "MigrationReport must not hold arbitrary Object references");
		}
	}

	@Test
	void binderRejectsShadowedSuperclassFieldPhX03() throws Exception {
		Map<String, byte[]> compiled = compileAll(Map.of(
			"test.shadow.Base", """
				package test.shadow;
				public class Base {
					public int shared = 10;
				}
				""",
			"test.shadow.Sub", """
				package test.shadow;
				public class Sub extends Base {
					public int own = 1;
				}
				"""
		));
		byte[] baseBytes = compiled.get("test.shadow.Base");
		byte[] subV1 = compiled.get("test.shadow.Sub");
		byte[] subV2Shadow = compileAll(Map.of(
			"test.shadow.Base", """
				package test.shadow;
				public class Base {
					public int shared = 10;
				}
				""",
			"test.shadow.Sub", """
				package test.shadow;
				import remold.annotation.RemoldMigration;
				import remold.migration.MigrationContext;
				import remold.migration.MigrationResult;
				import remold.migration.OldStateSnapshot;
				public class Sub extends Base {
					public int own = 1;
					public int shared;
					@RemoldMigration(reads = { "own:I" }, writes = { "shared:I" })
					private static MigrationResult mig(OldStateSnapshot old, MigrationContext ctx) {
						return MigrationResult.builder().setInt("shared", old.getInt("own") * 5).build();
					}
				}
				"""
		)).get("test.shadow.Sub");

		MigrationBinder.BindResult res = MigrationBinder.resolve(
			getClass().getClassLoader(), "test.shadow.Sub", subV1, subV2Shadow,
			internal -> "test/shadow/Base".equals(internal) ? baseBytes : null
		);
		assertEquals(MigrationBinder.OutcomeKind.INVALID_BINDING, res.kind());
		assertTrue(res.reason().contains("PH-X03"), "Must reject shadowed superclass field: " + res.reason());
	}

	@Test
	void crossLoaderGateIgnoresLayoutPredictorEphemeralLoaderButRejectsRealPeer() throws Exception {
		byte[] bytes = compile("test.eph.Sample", """
			package test.eph;
			public class Sample { public int x; }
			""");
		ClassLoader realA = new ClassLoader(getClass().getClassLoader()) {
			@Override protected Class<?> findClass(String name) throws ClassNotFoundException {
				if ("test.eph.Sample".equals(name)) return defineClass(name, bytes, 0, bytes.length);
				throw new ClassNotFoundException(name);
			}
		};
		ClassLoader realB = new ClassLoader(getClass().getClassLoader()) {
			@Override protected Class<?> findClass(String name) throws ClassNotFoundException {
				if ("test.eph.Sample".equals(name)) return defineClass(name, bytes, 0, bytes.length);
				throw new ClassNotFoundException(name);
			}
		};
		LayoutPredictor.EphemeralClassLoader eph = new LayoutPredictor.EphemeralClassLoader(
			Map.of("test/eph/Sample", bytes), null, realA
		);
		Class<?> clsA = Class.forName("test.eph.Sample", false, realA);
		Class<?> clsEph = Class.forName("test.eph.Sample", false, eph);
		Class<?> clsB = Class.forName("test.eph.Sample", false, realB);

		assertTrue(LayoutPredictor.isEphemeralLoader(eph), "EphemeralClassLoader must be recognized");
		assertNull(CrossLoaderConflictGate.findConflict(clsA, new Class<?>[] { clsA, clsEph }),
			"Throwaway LayoutPredictor.EphemeralClassLoader must not cause a false cross-loader conflict");
		assertNotNull(CrossLoaderConflictGate.findConflict(clsA, new Class<?>[] { clsA, clsEph, clsB }),
			"A real second defining ClassLoader must still be rejected");
	}

	@Test
	void stageASkeletonAdoptsNewBodyForReusedMigrationEntryMethodName() throws Exception {
		byte[] v2 = compile("test.reuse.Item", """
			package test.reuse;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Item {
				public int a;
				public String label() { return "OLD_LABEL"; }
				@RemoldMigration(reads = { "z:I" }, writes = { "a:I" })
				private static MigrationResult migrate(OldStateSnapshot o, MigrationContext c) {
					return MigrationResult.builder().setInt("a", o.getInt("z")).build();
				}
			}
			""");
		byte[] v3 = compile("test.reuse.Item", """
			package test.reuse;
			import remold.annotation.RemoldMigration;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Item {
				public long b;
				public String label() { return "NEW_LABEL"; }
				@RemoldMigration(reads = { "a:I" }, writes = { "b:J" })
				private static MigrationResult migrate(OldStateSnapshot o, MigrationContext c) {
					return MigrationResult.builder().setLong("b", o.getInt("a") * 2L).build();
				}
			}
			""");
		byte[] stageA = StageAMigrationSkeleton.build(v2, v3, 7);
		ClassNode cn = new ClassNode();
		new ClassReader(stageA).accept(cn, 0);

		MethodNode label = null;
		MethodNode migrate = null;
		for (MethodNode mn : cn.methods) {
			if ("label".equals(mn.name)) label = mn;
			if ("migrate".equals(mn.name)) migrate = mn;
		}
		assertNotNull(label);
		assertNotNull(migrate);
		assertTrue(containsStringLdc(label, "OLD_LABEL"), "Normal method must keep OLD body in Stage A");
		assertFalse(containsStringLdc(label, "NEW_LABEL"), "Normal method must not expose NEW body in Stage A");
		assertTrue(containsStringLdc(migrate, "b") && containsStringLdc(migrate, "a"),
			"Reused-name @RemoldMigration method must adopt NEW body in Stage A");
		assertFalse(containsStringLdc(migrate, "z"),
			"Reused-name @RemoldMigration method must not retain previous round's body in Stage A");
	}

	@Test
	void inlinePlanFingerprintDetectsBodyHelperPrepareLambdaAndDeclDriftButIgnoresUnrelatedEdits() throws Exception {
		String cls = "test.planfp.Record";
		byte[] v1 = compile(cls, """
			package test.planfp;
			public class Record {
				public int id;
				public int extra;
			}
			""");
		byte[] v2Base = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				public String unrelated() { return "A"; }
				private static String fmt(String p, int x) { return p + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P1-"; }
				@RemoldMigration(reads = { "id:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id"))).build();
				}
			}
			""");
		byte[] v2UnrelatedEdit = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				// Added comment & changed unrelated method body: must NOT change inlinePlanFingerprint!
				public String unrelated() { return "B-" + id; }
				private static String fmt(String p, int x) { return p + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P1-"; }
				@RemoldMigration(reads = { "id:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id"))).build();
				}
			}
			""");
		byte[] v2BodyChanged = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				public String unrelated() { return "A"; }
				private static String fmt(String p, int x) { return p + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P1-"; }
				@RemoldMigration(reads = { "id:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id") + 1)).build();
				}
			}
			""");
		byte[] v2HelperChanged = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				public String unrelated() { return "A"; }
				private static String fmt(String p, int x) { return p + "#" + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P1-"; }
				@RemoldMigration(reads = { "id:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id"))).build();
				}
			}
			""");
		byte[] v2LambdaChanged = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				public String unrelated() { return "A"; }
				private static String fmt(String p, int x) { return p + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P1-"; }
				@RemoldMigration(reads = { "id:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n * 2);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id"))).build();
				}
			}
			""");
		byte[] v2PrepareChanged = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				public String unrelated() { return "A"; }
				private static String fmt(String p, int x) { return p + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P2-"; }
				@RemoldMigration(reads = { "id:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id"))).build();
				}
			}
			""");
		byte[] v2ReadsChanged = compile(cls, """
			package test.planfp;
			import java.util.function.IntFunction;
			import remold.annotation.RemoldMigration;
			import remold.annotation.RemoldMigrationPrepare;
			import remold.migration.MigrationContext;
			import remold.migration.MigrationResult;
			import remold.migration.OldStateSnapshot;
			public class Record {
				public int id;
				public int extra;
				public String label;
				public String unrelated() { return "A"; }
				private static String fmt(String p, int x) { return p + x; }
				@RemoldMigrationPrepare
				private static Object prep() { return "P1-"; }
				@RemoldMigration(reads = { "id:I", "extra:I" }, writes = { "label:Ljava/lang/String;" })
				private static MigrationResult migrate(OldStateSnapshot old, MigrationContext ctx) {
					IntFunction<String> fn = n -> fmt((String) ctx.sharedState(), n);
					return MigrationResult.builder().setRef("label", fn.apply(old.getInt("id"))).build();
				}
			}
			""");

		ClassLoader cl = getClass().getClassLoader();
		String fpBase = MigrationBinder.resolve(cl, cls, v1, v2Base, null).binding().inlinePlanFingerprint();
		String fpUnrelated = MigrationBinder.resolve(cl, cls, v1, v2UnrelatedEdit, null).binding().inlinePlanFingerprint();
		String fpBody = MigrationBinder.resolve(cl, cls, v1, v2BodyChanged, null).binding().inlinePlanFingerprint();
		String fpHelper = MigrationBinder.resolve(cl, cls, v1, v2HelperChanged, null).binding().inlinePlanFingerprint();
		String fpLambda = MigrationBinder.resolve(cl, cls, v1, v2LambdaChanged, null).binding().inlinePlanFingerprint();
		String fpPrepare = MigrationBinder.resolve(cl, cls, v1, v2PrepareChanged, null).binding().inlinePlanFingerprint();
		String fpReads = MigrationBinder.resolve(cl, cls, v1, v2ReadsChanged, null).binding().inlinePlanFingerprint();

		assertNotNull(fpBase);
		assertEquals(64, fpBase.length());
		assertEquals(fpBase, fpUnrelated, "Unrelated method/comment edits must not alter inline plan fingerprint");
		assertNotEquals(fpBase, fpBody, "Editing inline migration body must alter plan fingerprint");
		assertNotEquals(fpBase, fpHelper, "Editing same-class helper called by inline migration must alter plan fingerprint");
		assertNotEquals(fpBase, fpLambda, "Editing lambda inside inline migration must alter plan fingerprint");
		assertNotEquals(fpBase, fpPrepare, "Editing @RemoldMigrationPrepare body must alter plan fingerprint");
		assertNotEquals(fpBase, fpReads, "Changing reads declaration must alter plan fingerprint");
	}

	private static boolean containsStringLdc(MethodNode mn, String needle) {
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof LdcInsnNode && needle.equals(((LdcInsnNode) insn).cst)) {
				return true;
			}
		}
		return false;
	}

	private static boolean markerPutPrecedesFieldPut(MethodNode mn, String markerName, String fieldName) {
		int markerPos = -1;
		int targetPos = -1;
		int idx = 0;
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext(), idx++) {
			if (insn.getOpcode() == Opcodes.PUTFIELD && insn instanceof FieldInsnNode) {
				FieldInsnNode fi = (FieldInsnNode) insn;
				if (markerName.equals(fi.name) && markerPos < 0) markerPos = idx;
				if (fieldName.equals(fi.name) && targetPos < 0) targetPos = idx;
			}
		}
		return markerPos >= 0 && targetPos > markerPos;
	}

	private static Map<String, byte[]> compileAll(Map<String, String> sources) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8);
		Map<String, ByteArrayOutputStream> out = new LinkedHashMap<>();
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(
				Location location, String name, JavaFileObject.Kind kind, FileObject sibling
			) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				out.put(name, baos);
				return new SimpleJavaFileObject(
					URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind
				) {
					@Override public OutputStream openOutputStream() { return baos; }
				};
			}
		};
		java.util.List<JavaFileObject> units = new java.util.ArrayList<>();
		for (Map.Entry<String, String> e : sources.entrySet()) {
			units.add(new SimpleJavaFileObject(
				URI.create("string:///" + e.getKey().replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
			) {
				@Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
			});
		}
		Boolean ok = compiler.getTask(null, fm, diags, List.of("-g", "-proc:none"), null, units).call();
		try { fm.close(); } catch (IOException ignored) { }
		assertTrue(Boolean.TRUE.equals(ok), "Compile failed: " + diags.getDiagnostics());
		Map<String, byte[]> res = new LinkedHashMap<>();
		for (Map.Entry<String, ByteArrayOutputStream> e : out.entrySet()) {
			res.put(e.getKey(), e.getValue().toByteArray());
		}
		return res;
	}

	private static int countMarkerPutfields(MethodNode mn, String markerName) {
		int count = 0;
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.PUTFIELD && insn instanceof FieldInsnNode) {
				FieldInsnNode fi = (FieldInsnNode) insn;
				if (markerName.equals(fi.name)) count++;
			}
		}
		return count;
	}

	private static byte[] compile(String className, String source) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8);
		Map<String, ByteArrayOutputStream> out = new LinkedHashMap<>();
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(
				Location location, String name, JavaFileObject.Kind kind, FileObject sibling
			) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				out.put(name, baos);
				return new SimpleJavaFileObject(
					URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind
				) {
					@Override public OutputStream openOutputStream() { return baos; }
				};
			}
		};
		JavaFileObject unit = new SimpleJavaFileObject(
			URI.create("string:///" + className.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
		) {
			@Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
		};
		Boolean ok = compiler.getTask(
			null, fm, diags, List.of("-g", "-proc:none"), null, Collections.singletonList(unit)
		).call();
		try { fm.close(); } catch (IOException ignored) { }
		assertTrue(Boolean.TRUE.equals(ok), "Compile failed: " + diags.getDiagnostics());
		return out.get(className).toByteArray();
	}
}
