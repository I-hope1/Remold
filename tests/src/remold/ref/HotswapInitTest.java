package remold.ref;

import org.junit.jupiter.api.Test;
import remold.ClassDiffUtil;
import remold.InstanceTracker;
import remold.Reflect;
import remold.ref.InitFix.FieldDecision;
import remold.ref.InitFix.FieldStatus;
import remold.ref.InitFix.PatchReport;
import sun.misc.Unsafe;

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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure-JVM acceptance and anti-vacuity suite for {@code @HotswapInit} (T4 explicit escape hatch,
 * {@code docs/initfix/09-hotswapinit-design.md} §5.1–§5.3: T1–T14 + controls).
 */
@SuppressWarnings("removal")
class HotswapInitTest {

	private static final Unsafe UNSAFE = Reflect.UNSAFE;

	// ---- T1: Branching T3-rejected field accepted with @HotswapInit + negative controls ----
	@Test
	void t1BranchingInitializerAcceptedWithHotswapInitAndRejectedWithoutIt() throws Exception {
		String cn = "test.hsi.T1Host";
		byte[] v1 = compile(cn, """
			package test.hsi;
			public class T1Host {
				public int seed = 5;
			}
			""");
		byte[] v2NoAnn = compile(cn, """
			package test.hsi;
			public class T1Host {
				public int seed = 5;
				public String tag = System.nanoTime() > 0 ? "live" : "other";
			}
			""");
		byte[] v2WithAnn = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T1Host {
				public int seed = 5;
				@HotswapInit
				public String tag = System.nanoTime() > 0 ? "live" : "other";
				private static String hotswapInit$tag() { return "from-producer"; }
			}
			""");

		// Control: without @HotswapInit, tag MUST be rejected and remain null.
		Class<?> clsNo = load(cn, v2NoAnn);
		Object instNo = clsNo.getDeclaredConstructor().newInstance();
		setField(clsNo, instNo, "tag", null);
		InstanceTracker.register(instNo);
		PatchReport repNo = runTransform(clsNo, v1, v2NoAnn);
		assertEquals(FieldStatus.REJECTED, repNo.instanceFields().get("tag").status());
		assertNull(getField(clsNo, instNo, "tag"));

		// With @HotswapInit: accepted, producerFields contains "tag", instance patched to "from-producer".
		Class<?> clsYes = load(cn, v2WithAnn);
		Object instYes = clsYes.getDeclaredConstructor().newInstance();
		setField(clsYes, instYes, "tag", null);
		Object occupied = clsYes.getDeclaredConstructor().newInstance();
		setField(clsYes, occupied, "tag", "KEEP_ME");
		InstanceTracker.register(instYes);
		InstanceTracker.register(occupied);
		PatchReport repYes = runTransform(clsYes, v1, v2WithAnn);
		assertEquals(FieldStatus.ACCEPTED, repYes.instanceFields().get("tag").status());
		assertTrue(repYes.producerFields().contains("tag"));
		assertEquals("from-producer", getField(clsYes, instYes, "tag"));
		assertEquals("KEEP_ME", getField(clsYes, occupied, "tag"), "Conditional CAS must preserve non-default value");

		// Unrelated-input control: annotation on another field leaves unannotated branching field rejected.
		String cn2 = "test.hsi.T1Other";
		byte[] v1o = compile(cn2, "package test.hsi; public class T1Other {}");
		byte[] v2o = compile(cn2, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T1Other {
				public String target = System.nanoTime() > 0 ? "a" : "b";
				@HotswapInit
				public String other = System.nanoTime() > 0 ? "c" : "d";
				private static String hotswapInit$other() { return "other-ok"; }
			}
			""");
		Class<?> clsO = load(cn2, v2o);
		Object instO = clsO.getDeclaredConstructor().newInstance();
		setField(clsO, instO, "target", null);
		setField(clsO, instO, "other", null);
		InstanceTracker.register(instO);
		PatchReport repO = runTransform(clsO, v1o, v2o);
		assertEquals(FieldStatus.REJECTED, repO.instanceFields().get("target").status());
		assertNull(getField(clsO, instO, "target"));
		assertEquals("other-ok", getField(clsO, instO, "other"));
	}

	// ---- T2: Receiver-less producer evaluated ONCE per hot-swap across multiple instances ----
	@Test
	void t2ReceiverlessProducerEvaluatedExactlyOnceAcrossInstances() throws Exception {
		String cn = "test.hsi.T2Host";
		byte[] v1 = compile(cn, "package test.hsi; public class T2Host { public static int calls = 0; }");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T2Host {
				public static int calls = 0;
				@HotswapInit
				public String cfg = System.nanoTime() > 0 ? "ctor" : "alt";
				private static String hotswapInit$cfg() {
					calls++;
					return new String("shared-cfg-" + calls);
				}
			}
			""");
		Class<?> cls = load(cn, v2);
		Object[] list = new Object[5];
		for (int i = 0; i < list.length; i++) {
			list[i] = cls.getDeclaredConstructor().newInstance();
			setField(cls, list[i], "cfg", null);
			InstanceTracker.register(list[i]);
		}
		PatchReport rep = runTransform(cls, v1, v2);
		assertEquals(FieldStatus.ACCEPTED, rep.instanceFields().get("cfg").status());
		assertEquals(1, cls.getField("calls").getInt(null), "Receiver-less producer MUST run exactly once");
		Object first = getField(cls, list[0], "cfg");
		assertEquals("shared-cfg-1", first);
		for (int i = 1; i < list.length; i++) {
			assertSame(first, getField(cls, list[i], "cfg"), "All instances must read the same cached static slot value");
		}
	}

	// ---- T3: Receiver-taking producer evaluated once per instance with instance state ----
	@Test
	void t3ReceiverTakingProducerComputesPerInstanceValue() throws Exception {
		String cn = "test.hsi.T3Host";
		byte[] v1 = compile(cn, """
			package test.hsi;
			public class T3Host {
				public static int calls = 0;
				public int base;
				public T3Host(int base) { this.base = base; }
			}
			""");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T3Host {
				public static int calls = 0;
				public int base;
				@HotswapInit
				public String label = System.nanoTime() > 0 ? "x" : "y";
				public T3Host(int base) { this.base = base; }
				private static String hotswapInit$label(T3Host self) {
					calls++;
					return "val-" + (self.base * 10);
				}
			}
			""");
		Class<?> cls = load(cn, v2);
		Object a = cls.getConstructor(int.class).newInstance(3);
		Object b = cls.getConstructor(int.class).newInstance(7);
		setField(cls, a, "label", null);
		setField(cls, b, "label", null);
		InstanceTracker.register(a);
		InstanceTracker.register(b);
		runTransform(cls, v1, v2);
		assertEquals(2, cls.getField("calls").getInt(null));
		assertEquals("val-30", getField(cls, a, "label"));
		assertEquals("val-70", getField(cls, b, "label"));
	}

	// ---- T4: Static field producer ----
	@Test
	void t4StaticFieldProducer() throws Exception {
		String cn = "test.hsi.T4Host";
		byte[] v1 = compile(cn, "package test.hsi; public class T4Host {}");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T4Host {
				@HotswapInit
				public static String S = System.nanoTime() > 0 ? "ctor" : "alt";
				private static String hotswapInit$S() { return "static-prod"; }
			}
			""");
		Class<?> cls = load(cn, v2);
		cls.getField("S").set(null, null);
		PatchReport rep = runTransform(cls, v1, v2);
		assertEquals(FieldStatus.ACCEPTED, rep.staticFields().get("S").status());
		assertTrue(rep.producerFields().contains("S"));
		assertEquals("static-prod", cls.getField("S").get(null));
	}

	// ---- T5: Cycle detection (direct & indirect via helper) + non-target read allowed ----
	@Test
	void t5CycleReadingTargetFieldRejectedAndNonTargetAllowed() throws Exception {
		String cn = "test.hsi.T5Cycle";
		byte[] v1 = compile(cn, "package test.hsi; public class T5Cycle { public int existing = 9; }");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T5Cycle {
				public int existing = 9;
				public int peerNew = 42;
				@HotswapInit
				public int badDirect = System.nanoTime() > 0 ? 1 : 2;
				@HotswapInit
				public int badIndirect = System.nanoTime() > 0 ? 1 : 2;
				@HotswapInit
				public int okReadsExisting = System.nanoTime() > 0 ? 1 : 2;
				private static int hotswapInit$badDirect(T5Cycle s) { return s.peerNew + 1; }
				private static int hotswapInit$badIndirect(T5Cycle s) { return helper(s); }
				private static int helper(T5Cycle s) { return s.peerNew + 2; }
				private static int hotswapInit$okReadsExisting(T5Cycle s) { return s.existing + 100; }
			}
			""");
		Class<?> cls = load(cn, v2);
		Object inst = cls.getDeclaredConstructor().newInstance();
		setIntField(cls, inst, "badDirect", 0);
		setIntField(cls, inst, "badIndirect", 0);
		setIntField(cls, inst, "okReadsExisting", 0);
		InstanceTracker.register(inst);
		PatchReport rep = runTransform(cls, v1, v2);

		FieldDecision d1 = rep.instanceFields().get("badDirect");
		FieldDecision d2 = rep.instanceFields().get("badIndirect");
		assertEquals(FieldStatus.REJECTED, d1.status());
		assertTrue(d1.reason().toLowerCase(Locale.ROOT).contains("cycle"), d1.reason());
		assertEquals(FieldStatus.REJECTED, d2.status());
		assertTrue(d2.reason().toLowerCase(Locale.ROOT).contains("cycle"), d2.reason());
		assertEquals(0, cls.getField("badDirect").getInt(inst));
		assertEquals(0, cls.getField("badIndirect").getInt(inst));

		assertEquals(FieldStatus.ACCEPTED, rep.instanceFields().get("okReadsExisting").status());
		assertEquals(109, cls.getField("okReadsExisting").getInt(inst));
	}

	// ---- T6: Incompatible return descriptor (long -> int, no boxing) rejected; subtype allowed ----
	@Test
	void t6SignatureCompatibilityCheck() throws Exception {
		String cn = "test.hsi.T6Sig";
		byte[] v1 = compile(cn, "package test.hsi; public class T6Sig {}");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T6Sig {
				@HotswapInit
				public int narrow = System.nanoTime() > 0 ? 1 : 2;
				@HotswapInit
				public int boxed = System.nanoTime() > 0 ? 1 : 2;
				@HotswapInit
				public CharSequence sub = System.nanoTime() > 0 ? "a" : "b";
				private static long hotswapInit$narrow() { return 10L; }
				private static Integer hotswapInit$boxed() { return 10; }
				private static String hotswapInit$sub() { return "subtype-ok"; }
			}
			""");
		Class<?> cls = load(cn, v2);
		Object inst = cls.getDeclaredConstructor().newInstance();
		setField(cls, inst, "sub", null);
		InstanceTracker.register(inst);
		PatchReport rep = runTransform(cls, v1, v2);

		FieldDecision dn = rep.instanceFields().get("narrow");
		assertEquals(FieldStatus.REJECTED, dn.status());
		assertTrue(dn.reason().toLowerCase(Locale.ROOT).contains("descriptor"), dn.reason());
		FieldDecision db = rep.instanceFields().get("boxed");
		assertEquals(FieldStatus.REJECTED, db.status());
		assertTrue(db.reason().toLowerCase(Locale.ROOT).contains("descriptor"), db.reason());

		assertEquals(FieldStatus.ACCEPTED, rep.instanceFields().get("sub").status());
		assertEquals("subtype-ok", getField(cls, inst, "sub"));
	}

	// ---- T7: No repeat trigger on v2 -> v3 body-only reload ----
	@Test
	void t7NoRepeatTriggerOnSubsequentMethodOnlyReload() throws Exception {
		String cn = "test.hsi.T7Repeat";
		byte[] v1 = compile(cn, "package test.hsi; public class T7Repeat { public static int calls = 0; }");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T7Repeat {
				public static int calls = 0;
				@HotswapInit
				public String tag = System.nanoTime() > 0 ? "a" : "b";
				private static String hotswapInit$tag() { calls++; return "v2"; }
				public int m() { return 1; }
			}
			""");
		byte[] v3 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T7Repeat {
				public static int calls = 0;
				@HotswapInit
				public String tag = System.nanoTime() > 0 ? "a" : "b";
				private static String hotswapInit$tag() { calls++; return "v3"; }
				public int m() { return 2; }
			}
			""");
		Class<?> cls = load(cn, v3);
		Object inst = cls.getDeclaredConstructor().newInstance();
		setField(cls, inst, "tag", null);
		InstanceTracker.register(inst);

		runTransform(cls, v1, v2);
		assertEquals(1, cls.getField("calls").getInt(null));

		// v2 -> v3: tag already exists -> must NOT trigger producer again.
		runTransform(cls, v2, v3);
		assertEquals(1, cls.getField("calls").getInt(null), "Producer must not re-run on method-only reload");

		// Control: re-running v1 -> v3 diff (treating tag as newly added) DOES bump count to 2.
		runTransform(cls, v1, v3);
		assertEquals(2, cls.getField("calls").getInt(null));
	}

	// ---- T8: Scope — adding @HotswapInit to an EXISTING field does NOT pull it into candidates ----
	@Test
	void t8ExistingFieldNotPulledIntoCandidateSet() throws Exception {
		String cn = "test.hsi.T8Scope";
		byte[] v1 = compile(cn, """
			package test.hsi;
			public class T8Scope {
				public static int calls = 0;
				public String existing = "init";
			}
			""");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T8Scope {
				public static int calls = 0;
				@HotswapInit
				public String existing = "init";
				private static String hotswapInit$existing() { calls++; return "changed"; }
			}
			""");
		Class<?> cls = load(cn, v2);
		Object inst = cls.getDeclaredConstructor().newInstance();
		setField(cls, inst, "existing", null);
		InstanceTracker.register(inst);
		PatchReport rep = runTransform(cls, v1, v2);
		assertFalse(rep.instanceFields().containsKey("existing"));
		assertEquals(0, cls.getField("calls").getInt(null));
		assertNull(getField(cls, inst, "existing"));
	}

	// ---- T9: T0 zero-equivalent field NOT resurrected by @HotswapInit ----
	@Test
	void t9ZeroEquivalentFieldNotResurrected() throws Exception {
		String cn = "test.hsi.T9Zero";
		byte[] v1 = compile(cn, "package test.hsi; public class T9Zero {}");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T9Zero {
				public static int calls = 0;
				@HotswapInit
				public int z = 0;
				private static int hotswapInit$z() { calls++; return 99; }
			}
			""");
		Class<?> cls = load(cn, v2);
		Object inst = cls.getDeclaredConstructor().newInstance();
		InstanceTracker.register(inst);
		PatchReport rep = runTransform(cls, v1, v2);
		assertEquals(FieldStatus.NOTHING_TO_PATCH, rep.instanceFields().get("z").status());
		assertEquals(0, cls.getField("calls").getInt(null));
		assertEquals(0, cls.getField("z").getInt(inst));
	}

	// ---- T10: @HotswapInit + @RemoldReinit(OVERWRITE) forces overwrite of existing non-default value ----
	@Test
	void t10CombinedWithRemoldReinitOverwrite() throws Exception {
		String cn = "test.hsi.T10Combo";
		byte[] v1 = compile(cn, """
			package test.hsi;
			public class T10Combo {
				public int x = 1;
			}
			""");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			import remold.annotation.RemoldReinit;
			public class T10Combo {
				@HotswapInit
				@RemoldReinit(mode = RemoldReinit.Mode.OVERWRITE)
				public int x = 0;
				private static int hotswapInit$x() { return 777; }
			}
			""");
		Class<?> cls = load(cn, v2);
		Object inst = cls.getDeclaredConstructor().newInstance();
		setIntField(cls, inst, "x", 123);
		InstanceTracker.register(inst);
		PatchReport rep = runTransform(cls, v1, v2);
		assertEquals(FieldStatus.ACCEPTED, rep.instanceFields().get("x").status());
		assertEquals(777, cls.getField("x").getInt(inst), "Must force-overwrite non-default 123 with 777");
	}

	// ---- T11, T12, T13: Exception quota, isolation of sibling field, and NOT written to FieldLedger ----
	@Test
	void t11T12T13ExceptionQuotaSiblingIsolationAndNoFieldLedger() throws Exception {
		// T11: first 3 fail, remaining 5 succeed.
		String cn11 = "test.hsi.T11Partial";
		byte[] v1_11 = compile(cn11, "package test.hsi; public class T11Partial { public int idx; public T11Partial(int i){idx=i;} }");
		byte[] v2_11 = compile(cn11, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T11Partial {
				public int idx;
				@HotswapInit
				public int val = System.nanoTime() > 0 ? 1 : 2;
				public T11Partial(int i) { this.idx = i; }
				private static int hotswapInit$val(T11Partial s) {
					if (s.idx < 3) throw new IllegalStateException("boom-" + s.idx);
					return s.idx * 100;
				}
			}
			""");
		Class<?> cls11 = load(cn11, v2_11);
		Object[] objs11 = new Object[8];
		for (int i = 0; i < objs11.length; i++) {
			objs11[i] = cls11.getConstructor(int.class).newInstance(i);
			setIntField(cls11, objs11[i], "val", 0);
			InstanceTracker.register(objs11[i]);
		}
		PatchReport rep11 = runTransform(cls11, v1_11, v2_11);
		assertEquals(FieldStatus.ACCEPTED, rep11.instanceFields().get("val").status());
		for (int i = 0; i < 3; i++) assertEquals(0, cls11.getField("val").getInt(objs11[i]));
		for (int i = 3; i < 8; i++) assertEquals(i * 100, cls11.getField("val").getInt(objs11[i]));
		assertTrue(rep11.runtimeSkippedFields().containsKey("val"), "Report must record runtime failure");
		assertFalse(hasUnpatched(cls11, "val"), "T13: runtime failure must NOT enter FieldLedger");

		// T12: quota exhaustion (all 12 throw) -> skippedFields populated, sibling field still patched, NOT in FieldLedger.
		String cn12 = "test.hsi.T12Exhaust";
		byte[] v1_12 = compile(cn12, "package test.hsi; public class T12Exhaust { public static int attempts = 0; }");
		byte[] v2_12 = compile(cn12, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T12Exhaust {
				public static int attempts = 0;
				@HotswapInit
				public int bad = System.nanoTime() > 0 ? 1 : 2;
				public int good = 55;
				private static int hotswapInit$bad(T12Exhaust s) {
					attempts++;
					throw new RuntimeException("always-fail");
				}
			}
			""");
		Class<?> cls12 = load(cn12, v2_12);
		Object[] objs12 = new Object[12];
		for (int i = 0; i < objs12.length; i++) {
			objs12[i] = cls12.getDeclaredConstructor().newInstance();
			setIntField(cls12, objs12[i], "bad", 0);
			setIntField(cls12, objs12[i], "good", 0);
			InstanceTracker.register(objs12[i]);
		}
		PatchReport rep12 = runTransform(cls12, v1_12, v2_12);
		int attempts = cls12.getField("attempts").getInt(null);
		assertTrue(attempts <= InitFix.MAX_INSTANCE_FAILURES_PER_FIELD,
			"Expected bounded attempts <= " + InitFix.MAX_INSTANCE_FAILURES_PER_FIELD + ", got " + attempts);
		String skipReason = rep12.runtimeSkippedFields().get("bad");
		assertNotNull(skipReason, "Exhausted producer field must be recorded in runtimeSkippedFields");
		assertTrue(skipReason.startsWith("skipped:"), skipReason);
		for (Object o : objs12) {
			assertEquals(55, cls12.getField("good").getInt(o), "Sibling field must still be patched");
		}
		assertFalse(hasUnpatched(cls12, "bad"), "T13: exhausted producer must NOT enter FieldLedger");
	}

	// ---- T14: Missing producer method (e.g. after field rename) rejected cleanly without falling back ----
	@Test
	void t14MissingProducerRejectedWithoutFallback() throws Exception {
		String cn = "test.hsi.T14Missing";
		byte[] v1 = compile(cn, "package test.hsi; public class T14Missing {}");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T14Missing {
				@HotswapInit
				public int renamed = 42;
				private static int hotswapInit$oldName() { return 99; }
			}
			""");
		Class<?> cls = load(cn, v2);
		Object inst = cls.getDeclaredConstructor().newInstance();
		setIntField(cls, inst, "renamed", 0);
		InstanceTracker.register(inst);
		PatchReport rep = runTransform(cls, v1, v2);
		FieldDecision d = rep.instanceFields().get("renamed");
		assertEquals(FieldStatus.REJECTED, d.status());
		assertTrue(d.reason().contains("hotswapInit$renamed"), d.reason());
		assertEquals(0, cls.getField("renamed").getInt(inst), "Must NOT fall back to slicing 42 when producer is missing");
	}

	// ---- Receiver-less producer evaluation failure isolates that field & leaves sibling intact ----
	@Test
	void receiverlessProducerEvalFailureIsolatesFieldAndSkipsLedger() throws Exception {
		String cn = "test.hsi.T15EvalFail";
		byte[] v1 = compile(cn, "package test.hsi; public class T15EvalFail { public static int calls = 0; }");
		byte[] v2 = compile(cn, """
			package test.hsi;
			import remold.annotation.HotswapInit;
			public class T15EvalFail {
				public static int calls = 0;
				@HotswapInit
				public String bad = System.nanoTime() > 0 ? "a" : "b";
				public int ok = 88;
				private static String hotswapInit$bad() {
					calls++;
					throw new IllegalStateException("config-missing");
				}
			}
			""");
		Class<?> cls = load(cn, v2);
		Object[] objs = new Object[3];
		for (int i = 0; i < objs.length; i++) {
			objs[i] = cls.getDeclaredConstructor().newInstance();
			setField(cls, objs[i], "bad", null);
			setIntField(cls, objs[i], "ok", 0);
			InstanceTracker.register(objs[i]);
		}
		PatchReport rep = runTransform(cls, v1, v2);
		assertEquals(1, cls.getField("calls").getInt(null), "Receiver-less eval must fail once, not per instance");
		assertTrue(rep.runtimeSkippedFields().containsKey("bad"));
		assertFalse(hasUnpatched(cls, "bad"));
		for (Object o : objs) {
			assertNull(getField(cls, o, "bad"));
			assertEquals(88, cls.getField("ok").getInt(o));
		}
	}

	// ---- Helpers ----

	private static boolean hasUnpatched(Class<?> host, String fieldName) {
		for (InitFix.UnpatchedField uf : InitFix.getUnpatchedFields(host)) {
			if (fieldName.equals(uf.fieldName())) return true;
		}
		return false;
	}

	private static PatchReport runTransform(Class<?> host, byte[] oldBytes, byte[] newBytes) {
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytes, newBytes);
		InitFix.transform(host, newBytes, diff);
		InitFix.afterRedefine(host);
		return InitFix.getLastReport(host);
	}

	private static Object getField(Class<?> cls, Object obj, String name) throws Exception {
		Field f = cls.getDeclaredField(name);
		f.setAccessible(true);
		return f.get(obj);
	}

	private static void setField(Class<?> cls, Object obj, String name, Object val) throws Exception {
		Field f = cls.getDeclaredField(name);
		UNSAFE.putObjectVolatile(obj, UNSAFE.objectFieldOffset(f), val);
	}

	private static void setIntField(Class<?> cls, Object obj, String name, int val) throws Exception {
		Field f = cls.getDeclaredField(name);
		UNSAFE.putIntVolatile(obj, UNSAFE.objectFieldOffset(f), val);
	}

	private static Class<?> load(String cn, byte[] bytes) throws Exception {
		ClassLoader cl = new ClassLoader(HotswapInitTest.class.getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if (cn.equals(name)) return defineClass(name, bytes, 0, bytes.length);
				throw new ClassNotFoundException(name);
			}
		};
		return Class.forName(cn, true, cl);
	}

	private static byte[] compile(String className, String source) {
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
