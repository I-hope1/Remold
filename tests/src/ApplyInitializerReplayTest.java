import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import remold.ClassDiffUtil;
import remold.RemoldAgent;
import remold.ref.ApplyInitializerReplay;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the A-tier Kotlin-apply replay analysis (whitelisted static holder,
 * straight-line {@code <clinit>}, constant {@code PUTFIELD} + single {@code PUTSTATIC} dest).
 *
 * <p>No DCEVM needed: the plan is pure bytecode analysis. Java fixtures are used because
 * javac emits the same static-initializer shape as the Kotlin {@code apply} inlining
 * (javap comparison of both shapes is recorded in {@code docs/initfix/13-kotlin-apply-replay.md} §2).</p>
 */
public class ApplyInitializerReplayTest {

	private static final String PROPERTY = ApplyInitializerReplay.HOLDERS_PROPERTY;

	@AfterEach
	void cleanup() {
		System.clearProperty(PROPERTY);
		for (String cls : new String[]{
			"ahr1.Turret", "ahp1.Turret", "ahnw1.Turret", "ahnc1.Turret", "ahref1.Turret",
			"ahfin1.Turret", "ahdesc1.Turret", "ahmulti1.Turret", "ahkind1.Turret", "ahsetter1.Turret",
			"ahold1.Turret", "ahinit1.Turret",
			"ahr4a1.Turret", "ahr4a2.Turret", "ahr4b1.Turret", "ahr4b2.Turret",
			"ahr4c1.Turret", "ahr4c2.Turret", "ahr4c3.Turret",
			"ahr5a1.Turret", "ahr5a2.Turret", "ahr5a3.Turret",
			"ahr5b1.Turret", "ahr5b2.Turret", "ahr5b3.Turret", "ahr5b4.Turret",
			"ahrctrl1.Turret", "aharr1.Turret", "ahvar1.Turret"}) {
			RemoldAgent.bytecodeCache.remove(cls);
		}
	}

	// ------------------------------------------------------------------------------------------------
	// Positive: whitelisted holder, constant drift, one object reachable from one static field.
	// ------------------------------------------------------------------------------------------------
	@Test
	void whitelistedHolderPlansConstantReplay() throws Exception {
		System.setProperty(PROPERTY, "ahr1.Blocks");
		Plan plan = planFor("ahr1", v1(), v2());
		assertTrue(plan.notices().isEmpty(), "unexpected notices: " + plan.notices());
		assertEquals(1, plan.fields().size(), "one field must be planned: " + plan.fields());
		ApplyInitializerReplay.ReplayField field = plan.fields().values().iterator().next();
		assertEquals("duo -> ahr1.Turret.health", field.key(), "diagnostic key");
		assertEquals("ahr1/Turret", field.targetClass(), "target class is the apply object type");
		assertEquals("duo", field.dest(), "destination static field");
		assertEquals("Lahr1/Turret;", field.destDesc(), "destination descriptor");
		assertEquals(Integer.valueOf(90), field.expected(), "expected = OLD initializer constant");
		assertEquals(Integer.valueOf(90), field.bootstrapArgument(), "old bootstrap constant");
		assertEquals(Integer.valueOf(100), field.newRaw(), "new constant pushed by the patch");
		assertEquals("90", field.oldText());
		assertEquals("100", field.newText());
		assertEquals("replayed", plan.decisions().get(field.key()), "decision");
	}

	@Test
	void emptyWhitelistMeansChannelOff() throws Exception {
		Plan plan = planFor("ahr1", v1(), v2());
		assertTrue(plan.fields().isEmpty(), "channel must be off: " + plan.fields());
		assertTrue(plan.notices().isEmpty(), "no notices while off: " + plan.notices());
		assertTrue(plan.decisions().isEmpty(), "no decisions while off: " + plan.decisions());
	}

	@Test
	void nonWhitelistedHolderIsIgnored() throws Exception {
		System.setProperty(PROPERTY, "other.Blocks");
		Plan plan = planFor("ahr1", v1(), v2());
		assertTrue(plan.fields().isEmpty(), "non-whitelisted holder must not be planned: " + plan.fields());
		assertTrue(plan.notices().isEmpty(), "non-whitelisted holder stays silent: " + plan.notices());
	}

	@Test
	void sameConstantIsNotPlanned() throws Exception {
		System.setProperty(PROPERTY, "ahr1.Blocks");
		Plan plan = planFor("ahr1", v1(), v1());
		assertTrue(plan.fields().isEmpty(), "same value has nothing to replay: " + plan.fields());
		assertTrue(plan.notices().isEmpty(), "no notices for an unchanged value: " + plan.notices());
	}

	@Test
	void primitiveFieldKindsArePlanned() throws Exception {
		String pkg = "ahkind1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", """
				package ahkind1;
				public class Turret {
				    public long cooldown;
				    public float speed;
				    public double armor;
				    public boolean active;
				    public Turret(String n) { }
				}
				""",
			pkg + ".Blocks", """
				package ahkind1;
				public class Blocks {
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.cooldown = 5L;
				        t.speed = 1.5f;
				        t.armor = 2.5d;
				        t.active = true;
				        duo = t;
				    }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahkind1;
				public class Blocks {
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.cooldown = 7L;
				        t.speed = 2.5f;
				        t.armor = 3.5d;
				        t.active = false;
				        duo = t;
				    }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.notices().isEmpty(), "unexpected notices: " + plan.notices());
		assertEquals(4, plan.fields().size(), "all four primitive kinds must be planned: " + plan.fields());
		assertEquals(Long.valueOf(5L), plan.fields().get("duo -> ahkind1.Turret.cooldown").bootstrapArgument());
		assertEquals(Long.valueOf(7L), plan.fields().get("duo -> ahkind1.Turret.cooldown").newRaw());
		assertEquals(Float.valueOf(1.5f), plan.fields().get("duo -> ahkind1.Turret.speed").bootstrapArgument());
		assertEquals(Double.valueOf(2.5d), plan.fields().get("duo -> ahkind1.Turret.armor").bootstrapArgument());
		assertEquals(Boolean.TRUE, plan.fields().get("duo -> ahkind1.Turret.active").expected());
		assertEquals(Integer.valueOf(1), plan.fields().get("duo -> ahkind1.Turret.active").bootstrapArgument());
	}

	// ------------------------------------------------------------------------------------------------
	// Negative: non-constant initializers are refused with a notice (no drift can be proven).
	// ------------------------------------------------------------------------------------------------
	@Test
	void nonConstantOldInitializerIsRefusedWithNotice() throws Exception {
		String pkg = "ahnc1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahnc1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahnc1;
				public class Blocks {
				    static int base = 5;
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = base + 10;
				        duo = t;
				    }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahnc1;
				public class Blocks {
				    static int base = 5;
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = base + 20;
				        duo = t;
				    }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "non-constant old value must not be planned: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("not a compile-time constant")),
			"expected a constant-refusal notice, actual=" + plan.notices());
	}

	@Test
	void nonConstantNewInitializerIsRefusedWithNotice() throws Exception {
		String pkg = "ahnw1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahnw1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahnw1;
				public class Blocks {
				    static int base = 5;
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 90;
				        duo = t;
				    }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahnw1;
				public class Blocks {
				    static int base = 5;
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = base + 20;
				        duo = t;
				    }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "non-constant new value must not be planned: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("not a compile-time constant")),
			"expected a constant-refusal notice, actual=" + plan.notices());
	}

	@Test
	void referenceTypedFieldIsRefusedWithDecision() throws Exception {
		String pkg = "ahref1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahref1; public class Turret { public String name; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahref1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.name = "a"; duo = t; }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahref1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.name = "b"; duo = t; }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "reference fields are out of scope: " + plan.fields());
		assertTrue(plan.decisions().values().stream().anyMatch(v -> v.contains("reference-typed")),
			"expected a reference-type decision, actual=" + plan.decisions());
	}

	@Test
	void finalTargetFieldIsRefusedWithDecision() throws Exception {
		String pkg = "ahfin1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahfin1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahfin1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 90; duo = t; }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahfin1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 100; duo = t; }
				}
				""");
		Map<String, byte[]> v1 = LayoutGateAssert.compile(a);
		Map<String, byte[]> v2 = LayoutGateAssert.compile(b);
		// javac refuses to write a final field from another class's static initializer, so the
		// fixture marks the field final in bytecode only (same PUTFIELD shape, different metadata).
		v2.put(pkg + ".Turret", markFinal(v2.get(pkg + ".Turret"), "health", "I"));
		RemoldAgent.bytecodeCache.put(pkg + ".Turret", v2.get(pkg + ".Turret"));
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(v1.get(pkg + ".Blocks"), v2.get(pkg + ".Blocks"));
		ApplyInitializerReplay.Plan plan = ApplyInitializerReplay.plan(null, diff);
		assertTrue(plan.fields().isEmpty(), "final target must not be planned: " + plan.fields());
		assertTrue(plan.decisions().values().stream().anyMatch(v -> v.contains("final")),
			"expected a final-field decision, actual=" + plan.decisions());
	}

	@Test
	void destinationDescriptorMismatchIsRefusedWithNotice() throws Exception {
		String pkg = "ahdesc1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahdesc1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahdesc1;
				public class Blocks {
				    public static final Object duo;
				    static { Turret t = new Turret("duo"); t.health = 90; duo = t; }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahdesc1;
				public class Blocks {
				    public static final Object duo;
				    static { Turret t = new Turret("duo"); t.health = 100; duo = t; }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "descriptor mismatch must not be planned: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("does not match the apply object type")),
			"expected a descriptor-mismatch notice, actual=" + plan.notices());
	}

	@Test
	void multipleDestinationsForOneObjectAreRefusedWithNotice() throws Exception {
		String pkg = "ahmulti1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahmulti1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahmulti1;
				public class Blocks {
				    public static Turret duoA;
				    public static Turret duoB;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 90;
				        duoA = t;
				        duoB = t;
				    }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahmulti1;
				public class Blocks {
				    public static Turret duoA;
				    public static Turret duoB;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 100;
				        duoA = t;
				        duoB = t;
				    }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "shared object must not be planned: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("multiple static fields")),
			"expected a multiple-destination notice, actual=" + plan.notices());
	}

	@Test
	void kotlinVarSetterShapeIsRefusedAsEscape() throws Exception {
		String pkg = "ahsetter1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", """
				package ahsetter1;
				public class Turret {
				    private int health;
				    public Turret(String n) { }
				    public void setHealth(int h) { health = h; }
				    public int health() { return health; }
				}
				""",
			pkg + ".Blocks", """
				package ahsetter1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.setHealth(90); duo = t; }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahsetter1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.setHealth(100); duo = t; }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "method-call write is out of scope: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("escapes") && n.contains("method call")),
			"expected an escape notice naming the method call, actual=" + plan.notices());
	}

	@Test
	void holderWithoutApplyShapeIsSilent() throws Exception {
		String pkg = "ahinit1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahinit1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahinit1;
				public class Blocks {
				    public static int counter = 1;
				    public static final Turret duo;
				    static { duo = new Turret("duo"); }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahinit1;
				public class Blocks {
				    public static int counter = 2;
				    public static final Turret duo;
				    static { duo = new Turret("duo"); }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "no apply write site: " + plan.fields());
		assertTrue(plan.notices().isEmpty(), "no notice for a plain holder: " + plan.notices());
	}

	// ------------------------------------------------------------------------------------------------
	// R04: repeated PUTFIELD writes to the same field in straight-line <clinit>.
	// ------------------------------------------------------------------------------------------------
	@Test
	void repeatedPutFieldUsesFinalConstant() throws Exception {
		// R04a-1: old x = 1, new x = 20; x = 10 -> must replay 10 (not 20).
		String pkg1 = "ahr4a1";
		System.setProperty(PROPERTY, pkg1 + ".Blocks");
		Map<String, String> a1 = Map.of(
			pkg1 + ".Turret", "package ahr4a1; public class Turret { public int health; public Turret(String n) { } }",
			pkg1 + ".Blocks", """
				package ahr4a1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; duo = t; }
				}
				""");
		Map<String, String> b1 = Map.of(
			pkg1 + ".Turret", a1.get(pkg1 + ".Turret"),
			pkg1 + ".Blocks", """
				package ahr4a1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; t.health = 10; duo = t; }
				}
				""");
		Plan plan1 = planFor(pkg1, a1, b1);
		assertTrue(plan1.notices().isEmpty(), "unexpected notices: " + plan1.notices());
		assertEquals(1, plan1.fields().size(), "one field must be planned: " + plan1.fields());
		ApplyInitializerReplay.ReplayField field1 = plan1.fields().get("duo -> ahr4a1.Turret.health");
		assertNotNull(field1, "missing health replay: " + plan1.fields());
		assertEquals(Integer.valueOf(1), field1.expected(), "expected old value must be 1");
		assertEquals(Integer.valueOf(10), field1.newRaw(), "final new value must be 10 (not 20)");
		assertEquals("replayed", plan1.decisions().get(field1.key()));

		// R04a-2: old x = 10, new x = 20; x = 10 -> effective value unchanged, NO drift / NO replay!
		String pkg2 = "ahr4a2";
		System.setProperty(PROPERTY, pkg2 + ".Blocks");
		Map<String, String> a2 = Map.of(
			pkg2 + ".Turret", "package ahr4a2; public class Turret { public int health; public Turret(String n) { } }",
			pkg2 + ".Blocks", """
				package ahr4a2;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 10; duo = t; }
				}
				""");
		Map<String, String> b2 = Map.of(
			pkg2 + ".Turret", a2.get(pkg2 + ".Turret"),
			pkg2 + ".Blocks", """
				package ahr4a2;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; t.health = 10; duo = t; }
				}
				""");
		Plan plan2 = planFor(pkg2, a2, b2);
		assertTrue(plan2.fields().isEmpty(), "effective value is unchanged (10 -> 10), must not replay 20: " + plan2.fields());
		assertTrue(plan2.decisions().isEmpty(), "no decision when effective value is unchanged: " + plan2.decisions());
		assertTrue(plan2.notices().isEmpty(), "no notice when effective value is unchanged: " + plan2.notices());
	}

	@Test
	void repeatedPutFieldOverwrittenByNonConstantIsRefused() throws Exception {
		// R04b-1: old x = 1, new x = 20; x = nonConstant() -> must NOT replay 20!
		String pkg1 = "ahr4b1";
		System.setProperty(PROPERTY, pkg1 + ".Blocks");
		Map<String, String> a1 = Map.of(
			pkg1 + ".Turret", "package ahr4b1; public class Turret { public int health; public Turret(String n) { } }",
			pkg1 + ".Blocks", """
				package ahr4b1;
				public class Blocks {
				    static int compute() { return 42; }
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; duo = t; }
				}
				""");
		Map<String, String> b1 = Map.of(
			pkg1 + ".Turret", a1.get(pkg1 + ".Turret"),
			pkg1 + ".Blocks", """
				package ahr4b1;
				public class Blocks {
				    static int compute() { return 42; }
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; t.health = compute(); duo = t; }
				}
				""");
		Plan plan1 = planFor(pkg1, a1, b1);
		assertTrue(plan1.fields().isEmpty(), "earlier constant overwritten by non-constant must not replay: " + plan1.fields());
		assertTrue(plan1.decisions().isEmpty(), "refused non-constant must not be recorded as replayed: " + plan1.decisions());
		assertTrue(plan1.notices().stream().anyMatch(n -> n.contains("not a compile-time constant")),
			"expected constant-refusal notice, actual=" + plan1.notices());

		// R04b-2: old x = 1, new x = nonConstant(); x = 10 -> straight-line unconditional final constant 10.
		String pkg2 = "ahr4b2";
		System.setProperty(PROPERTY, pkg2 + ".Blocks");
		Map<String, String> a2 = Map.of(
			pkg2 + ".Turret", "package ahr4b2; public class Turret { public int health; public Turret(String n) { } }",
			pkg2 + ".Blocks", """
				package ahr4b2;
				public class Blocks {
				    static int compute() { return 42; }
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; duo = t; }
				}
				""");
		Map<String, String> b2 = Map.of(
			pkg2 + ".Turret", a2.get(pkg2 + ".Turret"),
			pkg2 + ".Blocks", """
				package ahr4b2;
				public class Blocks {
				    static int compute() { return 42; }
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = compute(); t.health = 10; duo = t; }
				}
				""");
		Plan plan2 = planFor(pkg2, a2, b2);
		assertTrue(plan2.notices().isEmpty(), "unexpected notices: " + plan2.notices());
		assertEquals(1, plan2.fields().size(), "final unconditional constant 10 should replay: " + plan2.fields());
		assertEquals(Integer.valueOf(10), plan2.fields().get("duo -> ahr4b2.Turret.health").newRaw());
	}

	@Test
	void repeatedPutFieldInOldClinitUsesFinalOldConstant() throws Exception {
		// R04c-1: old x = 1; x = 5, new x = 1; x = 10 -> expected = 5, new = 10.
		String pkg1 = "ahr4c1";
		System.setProperty(PROPERTY, pkg1 + ".Blocks");
		Map<String, String> a1 = Map.of(
			pkg1 + ".Turret", "package ahr4c1; public class Turret { public int health; public Turret(String n) { } }",
			pkg1 + ".Blocks", """
				package ahr4c1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; t.health = 5; duo = t; }
				}
				""");
		Map<String, String> b1 = Map.of(
			pkg1 + ".Turret", a1.get(pkg1 + ".Turret"),
			pkg1 + ".Blocks", """
				package ahr4c1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; t.health = 10; duo = t; }
				}
				""");
		Plan plan1 = planFor(pkg1, a1, b1);
		assertTrue(plan1.notices().isEmpty(), "unexpected notices: " + plan1.notices());
		assertEquals(1, plan1.fields().size(), "one field must be planned: " + plan1.fields());
		ApplyInitializerReplay.ReplayField field1 = plan1.fields().get("duo -> ahr4c1.Turret.health");
		assertNotNull(field1);
		assertEquals(Integer.valueOf(5), field1.expected(), "old effective value must be 5 (not 1)");
		assertEquals(Integer.valueOf(10), field1.newRaw(), "new effective value must be 10 (not 1)");

		// R04c-2: old x = 1; x = 5, new x = 1; x = 5 -> unchanged effective value, NO replay.
		String pkg2 = "ahr4c2";
		System.setProperty(PROPERTY, pkg2 + ".Blocks");
		Map<String, String> a2 = Map.of(
			pkg2 + ".Turret", "package ahr4c2; public class Turret { public int health; public Turret(String n) { } }",
			pkg2 + ".Blocks", """
				package ahr4c2;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; t.health = 5; duo = t; }
				}
				""");
		Plan plan2 = planFor(pkg2, a2, a2);
		assertTrue(plan2.fields().isEmpty(), "same final value (5 -> 5) must not replay earlier write 1: " + plan2.fields());
		assertTrue(plan2.decisions().isEmpty(), "no decision when final value is unchanged: " + plan2.decisions());

		// R04c-3: old x = 5; x = nonConstant(), new x = 10 -> old effective value is non-constant, refused.
		String pkg3 = "ahr4c3";
		System.setProperty(PROPERTY, pkg3 + ".Blocks");
		Map<String, String> a3 = Map.of(
			pkg3 + ".Turret", "package ahr4c3; public class Turret { public int health; public Turret(String n) { } }",
			pkg3 + ".Blocks", """
				package ahr4c3;
				public class Blocks {
				    static int compute() { return 5; }
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 5; t.health = compute(); duo = t; }
				}
				""");
		Map<String, String> b3 = Map.of(
			pkg3 + ".Turret", a3.get(pkg3 + ".Turret"),
			pkg3 + ".Blocks", """
				package ahr4c3;
				public class Blocks {
				    static int compute() { return 5; }
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 10; duo = t; }
				}
				""");
		Plan plan3 = planFor(pkg3, a3, b3);
		assertTrue(plan3.fields().isEmpty(), "old value overwritten by non-constant must be refused: " + plan3.fields());
		assertTrue(plan3.notices().stream().anyMatch(n -> n.contains("not a compile-time constant")),
			"expected constant-refusal notice, actual=" + plan3.notices());
	}

	// ------------------------------------------------------------------------------------------------
	// R05: multi-object / multi-PUTSTATIC writes to the same static dest must poison the ENTIRE dest.
	// ------------------------------------------------------------------------------------------------
	@Test
	void multipleObjectsStoredToSameDestPoisonsEntireDest() throws Exception {
		// R05a-1: two apply objects both stored to duo -> 0 replay entries (neither 20 nor 30).
		String pkg1 = "ahr5a1";
		System.setProperty(PROPERTY, pkg1 + ".Blocks");
		Map<String, String> a1 = Map.of(
			pkg1 + ".Turret", "package ahr5a1; public class Turret { public int health; public Turret(String n) { } }",
			pkg1 + ".Blocks", """
				package ahr5a1;
				public class Blocks {
				    public static Turret duo;
				    static {
				        Turret t1 = new Turret("a"); t1.health = 10; duo = t1;
				        Turret t2 = new Turret("b"); t2.health = 15; duo = t2;
				    }
				}
				""");
		Map<String, String> b1 = Map.of(
			pkg1 + ".Turret", a1.get(pkg1 + ".Turret"),
			pkg1 + ".Blocks", """
				package ahr5a1;
				public class Blocks {
				    public static Turret duo;
				    static {
				        Turret t1 = new Turret("a"); t1.health = 20; duo = t1;
				        Turret t2 = new Turret("b"); t2.health = 30; duo = t2;
				    }
				}
				""");
		Plan plan1 = planFor(pkg1, a1, b1);
		assertTrue(plan1.fields().isEmpty(),
			"conflicting PUTSTATIC to duo must poison entire dest (neither 20 nor 30): " + plan1.fields());
		assertFalse(plan1.notices().isEmpty(), "expected a refusal notice for conflicting dest writes");

		// R05a-2: three objects stored to duo (checks poisoning is sticky) while independent dest other replays cleanly.
		String pkg2 = "ahr5a2";
		System.setProperty(PROPERTY, pkg2 + ".Blocks");
		Map<String, String> a2 = Map.of(
			pkg2 + ".Turret", "package ahr5a2; public class Turret { public int health; public Turret(String n) { } }",
			pkg2 + ".Blocks", """
				package ahr5a2;
				public class Blocks {
				    public static Turret duo;
				    public static final Turret other;
				    static {
				        Turret t1 = new Turret("a"); t1.health = 10; duo = t1;
				        Turret t2 = new Turret("b"); t2.health = 15; duo = t2;
				        Turret t3 = new Turret("c"); t3.health = 25; duo = t3;
				        Turret o = new Turret("o"); o.health = 90; other = o;
				    }
				}
				""");
		Map<String, String> b2 = Map.of(
			pkg2 + ".Turret", a2.get(pkg2 + ".Turret"),
			pkg2 + ".Blocks", """
				package ahr5a2;
				public class Blocks {
				    public static Turret duo;
				    public static final Turret other;
				    static {
				        Turret t1 = new Turret("a"); t1.health = 20; duo = t1;
				        Turret t2 = new Turret("b"); t2.health = 30; duo = t2;
				        Turret t3 = new Turret("c"); t3.health = 40; duo = t3;
				        Turret o = new Turret("o"); o.health = 100; other = o;
				    }
				}
				""");
		Plan plan2 = planFor(pkg2, a2, b2);
		assertEquals(1, plan2.fields().size(), "only independent dest other should replay: " + plan2.fields());
		assertFalse(plan2.fields().containsKey("duo -> ahr5a2.Turret.health"),
			"poisoned duo must have zero replay entries: " + plan2.fields());
		assertEquals(Integer.valueOf(100), plan2.fields().get("other -> ahr5a2.Turret.health").newRaw());
		assertTrue(plan2.notices().stream().anyMatch(n -> n.contains("duo")),
			"expected notice naming duo, actual=" + plan2.notices());

		// R05a-3: conflict only in old <clinit>, single clean write in new <clinit> -> still rejected!
		String pkg3 = "ahr5a3";
		System.setProperty(PROPERTY, pkg3 + ".Blocks");
		Map<String, String> a3 = Map.of(
			pkg3 + ".Turret", "package ahr5a3; public class Turret { public int health; public Turret(String n) { } }",
			pkg3 + ".Blocks", """
				package ahr5a3;
				public class Blocks {
				    public static Turret duo;
				    static {
				        Turret t1 = new Turret("a"); t1.health = 10; duo = t1;
				        Turret t2 = new Turret("b"); t2.health = 15; duo = t2;
				    }
				}
				""");
		Map<String, String> b3 = Map.of(
			pkg3 + ".Turret", a3.get(pkg3 + ".Turret"),
			pkg3 + ".Blocks", """
				package ahr5a3;
				public class Blocks {
				    public static Turret duo;
				    static {
				        Turret t1 = new Turret("a"); t1.health = 20; duo = t1;
				    }
				}
				""");
		Plan plan3 = planFor(pkg3, a3, b3);
		assertTrue(plan3.fields().isEmpty(),
			"conflicting PUTSTATIC in old <clinit> must refuse replay: " + plan3.fields());
		assertFalse(plan3.notices().isEmpty(), "expected notice for old <clinit> conflict");
	}

	@Test
	void destOverwrittenByNullOrOtherRefPoisonsDest() throws Exception {
		// R05b-1: new <clinit> writes duo = t1; duo = null; -> must poison duo!
		String pkg1 = "ahr5b1";
		System.setProperty(PROPERTY, pkg1 + ".Blocks");
		Map<String, String> a1 = Map.of(
			pkg1 + ".Turret", "package ahr5b1; public class Turret { public int health; public Turret(String n) { } }",
			pkg1 + ".Blocks", """
				package ahr5b1;
				public class Blocks {
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 10; duo = t; }
				}
				""");
		Map<String, String> b1 = Map.of(
			pkg1 + ".Turret", a1.get(pkg1 + ".Turret"),
			pkg1 + ".Blocks", """
				package ahr5b1;
				public class Blocks {
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; duo = t; duo = null; }
				}
				""");
		Plan plan1 = planFor(pkg1, a1, b1);
		assertTrue(plan1.fields().isEmpty(),
			"dest overwritten by null must be rejected: " + plan1.fields());
		assertTrue(plan1.notices().stream().anyMatch(n -> n.contains("duo")),
			"expected notice naming duo, actual=" + plan1.notices());

		// R05b-2: new <clinit> writes duo = t1; duo = fallback; -> must poison duo!
		String pkg2 = "ahr5b2";
		System.setProperty(PROPERTY, pkg2 + ".Blocks");
		Map<String, String> a2 = Map.of(
			pkg2 + ".Turret", "package ahr5b2; public class Turret { public int health; public Turret(String n) { } }",
			pkg2 + ".Blocks", """
				package ahr5b2;
				public class Blocks {
				    static Turret fallback = new Turret("fb");
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 10; duo = t; }
				}
				""");
		Map<String, String> b2 = Map.of(
			pkg2 + ".Turret", a2.get(pkg2 + ".Turret"),
			pkg2 + ".Blocks", """
				package ahr5b2;
				public class Blocks {
				    static Turret fallback = new Turret("fb");
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; duo = t; duo = fallback; }
				}
				""");
		Plan plan2 = planFor(pkg2, a2, b2);
		assertTrue(plan2.fields().isEmpty(),
			"dest overwritten by another reference must be rejected: " + plan2.fields());
		assertTrue(plan2.notices().stream().anyMatch(n -> n.contains("duo")),
			"expected notice naming duo, actual=" + plan2.notices());

		// R05b-3: new <clinit> writes duo = t1; duo = new Turret("plain"); (2nd has no apply writes) -> must poison duo!
		String pkg3 = "ahr5b3";
		System.setProperty(PROPERTY, pkg3 + ".Blocks");
		Map<String, String> a3 = Map.of(
			pkg3 + ".Turret", "package ahr5b3; public class Turret { public int health; public Turret(String n) { } }",
			pkg3 + ".Blocks", """
				package ahr5b3;
				public class Blocks {
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 10; duo = t; }
				}
				""");
		Map<String, String> b3 = Map.of(
			pkg3 + ".Turret", a3.get(pkg3 + ".Turret"),
			pkg3 + ".Blocks", """
				package ahr5b3;
				public class Blocks {
				    public static Turret duo;
				    static {
				        Turret t = new Turret("duo"); t.health = 20; duo = t;
				        duo = new Turret("plain");
				    }
				}
				""");
		Plan plan3 = planFor(pkg3, a3, b3);
		assertTrue(plan3.fields().isEmpty(),
			"dest overwritten by plain new object must be rejected: " + plan3.fields());
		assertTrue(plan3.notices().stream().anyMatch(n -> n.contains("duo")),
			"expected notice naming duo, actual=" + plan3.notices());

		// R05b-4: old <clinit> writes duo = t1; duo = null; new <clinit> writes duo = t1; -> must poison duo!
		String pkg4 = "ahr5b4";
		System.setProperty(PROPERTY, pkg4 + ".Blocks");
		Map<String, String> a4 = Map.of(
			pkg4 + ".Turret", "package ahr5b4; public class Turret { public int health; public Turret(String n) { } }",
			pkg4 + ".Blocks", """
				package ahr5b4;
				public class Blocks {
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 10; duo = t; duo = null; }
				}
				""");
		Map<String, String> b4 = Map.of(
			pkg4 + ".Turret", a4.get(pkg4 + ".Turret"),
			pkg4 + ".Blocks", """
				package ahr5b4;
				public class Blocks {
				    public static Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; duo = t; }
				}
				""");
		Plan plan4 = planFor(pkg4, a4, b4);
		assertTrue(plan4.fields().isEmpty(),
			"old dest overwritten by null must be rejected: " + plan4.fields());
		assertFalse(plan4.notices().isEmpty(), "expected refusal notice for old <clinit> overwrite");
	}

	@Test
	void positiveControlSingleObjectSingleDestCleanDrift() throws Exception {
		String pkg = "ahrctrl1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahrctrl1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahrctrl1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 1; duo = t; }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahrctrl1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 20; duo = t; }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.notices().isEmpty(), "unexpected notices: " + plan.notices());
		assertEquals(1, plan.fields().size(), "single clean drift must replay: " + plan.fields());
		ApplyInitializerReplay.ReplayField field = plan.fields().get("duo -> ahrctrl1.Turret.health");
		assertNotNull(field);
		assertEquals(Integer.valueOf(1), field.expected());
		assertEquals(Integer.valueOf(20), field.newRaw());
		assertEquals("replayed", plan.decisions().get(field.key()));
	}

	@Test
	void arrayStoreEscapeIsRefusedWithNotice() throws Exception {
		String pkg = "aharr1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package aharr1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package aharr1;
				public class Blocks {
				    public static final Turret[] all = new Turret[1];
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 90;
				        all[0] = t;
				        duo = t;
				    }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package aharr1;
				public class Blocks {
				    public static final Turret[] all = new Turret[1];
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 100;
				        all[0] = t;
				        duo = t;
				    }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "apply object stored in an array must not be planned: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("escapes") && n.contains("array")),
			"expected an array-escape notice, actual=" + plan.notices());
	}

	@Test
	void varargsEscapeIsRefusedWithNotice() throws Exception {
		String pkg = "ahvar1";
		System.setProperty(PROPERTY, pkg + ".Blocks");
		Map<String, String> a = Map.of(
			pkg + ".Turret", "package ahvar1; public class Turret { public int health; public Turret(String n) { } }",
			pkg + ".Blocks", """
				package ahvar1;
				public class Blocks {
				    static void register(Object... items) { }
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 90;
				        register(t);
				        duo = t;
				    }
				}
				""");
		Map<String, String> b = Map.of(
			pkg + ".Turret", a.get(pkg + ".Turret"),
			pkg + ".Blocks", """
				package ahvar1;
				public class Blocks {
				    static void register(Object... items) { }
				    public static final Turret duo;
				    static {
				        Turret t = new Turret("duo");
				        t.health = 100;
				        register(t);
				        duo = t;
				    }
				}
				""");
		Plan plan = planFor(pkg, a, b);
		assertTrue(plan.fields().isEmpty(), "apply object passed to varargs must not be planned: " + plan.fields());
		assertTrue(plan.notices().stream().anyMatch(n -> n.contains("escapes") && n.contains("array")),
			"expected an array-escape notice for varargs, actual=" + plan.notices());
	}

	// ==================== fixture helpers ====================

	private record Plan(Map<String, ApplyInitializerReplay.ReplayField> fields,
	                    Map<String, String> decisions,
	                    java.util.List<String> notices) {
	}

	private static Plan planFor(String pkg, Map<String, String> v1, Map<String, String> v2) throws Exception {
		Map<String, byte[]> b1 = LayoutGateAssert.compile(v1);
		Map<String, byte[]> b2 = LayoutGateAssert.compile(v2);
		RemoldAgent.bytecodeCache.put(pkg + ".Turret", b2.get(pkg + ".Turret"));
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(b1.get(pkg + ".Blocks"), b2.get(pkg + ".Blocks"));
		ApplyInitializerReplay.Plan plan = ApplyInitializerReplay.plan(null, diff);
		return new Plan(plan.fields(), plan.decisions(), plan.notices());
	}

	private static Map<String, String> v1() {
		return Map.of(
			"ahr1.Turret", "package ahr1; public class Turret { public int health; public Turret(String n) { } }",
			"ahr1.Blocks", """
				package ahr1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 90; duo = t; }
				}
				""");
	}

	private static Map<String, String> v2() {
		return Map.of(
			"ahr1.Turret", "package ahr1; public class Turret { public int health; public Turret(String n) { } }",
			"ahr1.Blocks", """
				package ahr1;
				public class Blocks {
				    public static final Turret duo;
				    static { Turret t = new Turret("duo"); t.health = 100; duo = t; }
				}
				""");
	}

	/** Mark a field {@code ACC_FINAL} in place (fixture-only bytecode patch; shape unchanged). */
	private static byte[] markFinal(byte[] bytes, String fieldName, String desc) {
		ClassReader reader = new ClassReader(bytes);
		var        node   = new org.objectweb.asm.tree.ClassNode();
		reader.accept(node, 0);
		boolean found = false;
		for (var field : node.fields) {
			if (field.name.equals(fieldName) && field.desc.equals(desc)) {
				field.access |= Opcodes.ACC_FINAL;
				found = true;
			}
		}
		assertTrue(found, "fixture field not found: " + fieldName + " " + desc);
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}
}
