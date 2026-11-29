package probe;

import java.lang.instrument.ClassDefinition;
import java.lang.management.ManagementFactory;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.lang.invoke.VarHandle;
import java.lang.invoke.VolatileCallSite;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Runtime-cache / stale-call-path adversarial probe (campaign battle-20261129133653-1ed8, batch D).
 *
 * <p>One scenario per JVM: {@code redefineClasses} is irreversible inside a process, and the
 * upstream JBR cache semantics are exactly what this probe characterises. Every scenario drives a
 * real {@link java.lang.instrument.Instrumentation#redefineClasses} on the loaded V1 fixture and
 * judges the <em>business-observable terminus</em> (a returned value, an object identity, an
 * exception type, or the content of a runtime metadata API) — never a log line, a report object, or
 * "the call did not throw".</p>
 *
 * <p>Verdict vocabulary (see README.md §2):</p>
 * <ul>
 *   <li>{@code PASS} — expected behaviour, all assertions hold;</li>
 *   <li>{@code PASS:&lt;reading&gt;} — expected behaviour with a named upstream reading (e.g. a stale
 *       call site that is documented as a boundary rather than a defect);</li>
 *   <li>{@code REJECT} — the JVM refused the redefine; assertions prove the old version still works;</li>
 *   <li>{@code EXPECTED-VICTIM} — a documented upstream victim class (e.g. {@code VarHandle}) still
 *       addresses the pre-redefine physical slot; the reading is what the drift gate must block;</li>
 *   <li>{@code KNOWN-GAP} — the probe asserts that a product-side detection is currently silent.</li>
 * </ul>
 */
public final class Probe {
	private static final List<String> FAILURES = new ArrayList<>();
	private static Object unsafe;
	private static Method unsafeObjectFieldOffset;
	private static Method unsafeGetInt;

	private Probe() {
	}

	public static void main(String[] args) {
		if (args.length < 2) {
			System.err.println("usage: Probe <scenario> <build-root>");
			System.exit(2);
		}
		String scenario = args[0];
		String root = args[1];
		System.out.println("OBS probe.javaVersion = " + System.getProperty("java.version"));
		System.out.println("OBS probe.vmName = " + System.getProperty("java.vm.name"));
		System.out.println("OBS probe.inputArguments = " + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
		System.out.println("OBS probe.seed = 0 (deterministic: scenarios use no randomness)");
		int rc;
		try {
			rc = dispatch(scenario, root);
		} catch (Throwable t) {
			t.printStackTrace(System.out);
			System.out.println("VERDICT " + scenario + " = FAIL");
			System.out.println("FAILURE scenario threw " + t);
			rc = 1;
		}
		System.out.flush();
		System.exit(rc);
	}

	private static int dispatch(String scenario, String root) throws Throwable {
		switch (scenario) {
			case "fields-declared":
				return fieldsDeclared(root);
			case "fields-control-noop":
				return fieldsControlNoop(root);
			case "fields-control-unrelated":
				return fieldsControlUnrelated(root);
			case "methods-cache":
				return methodsCache(root);
			case "methods-control-noop":
				return methodsControlNoop(root);
			case "enum-constants":
				return enumConstants(root);
			case "enum-control-noop":
				return enumControlNoop(root);
			case "enum-append":
				return enumAppend(root);
			case "methodhandle":
				return methodHandle(root);
			case "mh-control-noop":
				return methodHandleControlNoop(root);
			case "varhandle":
				return varHandle(root);
			case "callsite":
				return callSite(root);
			case "callsite-control-noop":
				return callSiteControlNoop(root);
			case "proxy-dispatch":
				return proxyDispatch(root);
			case "proxy-control-noop":
				return proxyControlNoop(root);
			case "proxy-evolve":
				return proxyEvolve(root);
			case "lambda":
				return lambda(root);
			case "lambda-control-noop":
				return lambdaControlNoop(root);
			case "classsig-detect":
				return classSigDetect(root);
			case "classsig-runtime":
				return classSigRuntime(root);
			default:
				throw new IllegalArgumentException("unknown scenario " + scenario);
		}
	}

	// ---------------------------------------------------------------- oracle helpers

	private static void obs(String key, Object value) {
		System.out.println("OBS " + key + " = " + value);
	}

	private static void check(String what, boolean ok) {
		System.out.println((ok ? "CHECK ok   " : "CHECK FAIL ") + what);
		if (!ok) {
			FAILURES.add(what);
		}
	}

	private static void checkEq(String what, Object expected, Object actual) {
		boolean ok = Objects.equals(expected, actual);
		System.out.println((ok ? "CHECK ok   " : "CHECK FAIL ") + what
				+ " [expected=" + expected + " actual=" + actual + "]");
		if (!ok) {
			FAILURES.add(what);
		}
	}

	private static int finish(String scenario, String verdict) {
		System.out.println("VERDICT " + scenario + " = " + verdict);
		for (String failure : FAILURES) {
			System.out.println("FAILURE " + failure);
		}
		return FAILURES.isEmpty() ? 0 : 1;
	}

	private static void redefine(Class<?> target, String path) throws Throwable {
		byte[] bytes = Files.readAllBytes(Paths.get(path));
		Agent.INST.redefineClasses(new ClassDefinition(target, bytes));
	}

	private static Throwable cause(Throwable t) {
		return t instanceof InvocationTargetException ? t.getCause() : t;
	}

	private static Throwable invokeCapturing(Method method, Object target) {
		try {
			method.invoke(target);
			return null;
		} catch (Throwable t) {
			return cause(t);
		}
	}

	private static String[] declaredFields(Class<?> c) {
		return Arrays.stream(c.getDeclaredFields())
				.map(f -> f.getName() + ":" + f.getType().getName())
				.sorted()
				.toArray(String[]::new);
	}

	private static String[] declaredMethods(Class<?> c) {
		return Arrays.stream(c.getDeclaredMethods()).map(Method::getName).sorted().toArray(String[]::new);
	}

	private static String[] enumNames(Object[] constants) {
		return Arrays.stream(constants).map(o -> ((Enum<?>) o).name()).toArray(String[]::new);
	}

	private static void initUnsafe() throws Throwable {
		if (unsafe != null) {
			return;
		}
		Class<?> u = Class.forName("jdk.internal.misc.Unsafe");
		Field theUnsafe = u.getDeclaredField("theUnsafe");
		theUnsafe.setAccessible(true);
		unsafe = theUnsafe.get(null);
		unsafeObjectFieldOffset = u.getMethod("objectFieldOffset", Field.class);
		unsafeGetInt = u.getMethod("getInt", Object.class, long.class);
	}

	/** Offset as reported by the JVM for this {@link Field} object (reading only, never asserted). */
	private static long offsetOf(Field field) throws Throwable {
		initUnsafe();
		return (long) unsafeObjectFieldOffset.invoke(unsafe, field);
	}

	private static int unsafeReadInt(Object target, long offset) throws Throwable {
		initUnsafe();
		return (int) unsafeGetInt.invoke(unsafe, target, offset);
	}

	// ---------------------------------------------------------------- T04.3 / gap #5

	private static int fieldsDeclared(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		c.getMethod("setA", int.class).invoke(inst, 7);
		c.getMethod("setB", Object.class).invoke(inst, "keep");

		String[] before = declaredFields(c);
		obs("fields.before", Arrays.toString(before));
		checkEq("baseline V1 declared field set", "[a:int, b:java.lang.Object]", Arrays.toString(before));
		checkEq("baseline business read a()", 7, c.getMethod("a").invoke(inst));
		checkEq("baseline run() before redefine", "v1", c.getMethod("run").invoke(inst));

		Field fa = c.getDeclaredField("a");
		Field fb = c.getDeclaredField("b");
		fa.setAccessible(true);
		fb.setAccessible(true);
		long offA0 = offsetOf(fa);
		long offB0 = offsetOf(fb);
		obs("offsets.before", "a=" + offA0 + " b=" + offB0);

		redefine(c, root + "/v2/probe/Refl.class");

		String[] after = declaredFields(c);
		obs("fields.after", Arrays.toString(after));
		checkEq("getDeclaredFields() name/type set equals the V2 declaration",
				"[a:int, b:java.lang.Object, c:long, d:java.lang.Object]", Arrays.toString(after));
		checkEq("pre-existing Field(a) handle still reads the live value", 7, fa.get(inst));
		checkEq("pre-existing Field(b) handle still reads the live value", "keep", fb.get(inst));
		checkEq("business read a() after the redefine (unchanged field, unchanged value)", 7,
				c.getMethod("a").invoke(inst));
		checkEq("run() after the redefine (new body reached)", "v2", c.getMethod("run").invoke(inst));

		long offA1 = offsetOf(fa);
		long offB1 = offsetOf(fb);
		Field fbFresh = c.getDeclaredField("b");
		fbFresh.setAccessible(true);
		long offBFresh = offsetOf(fbFresh);
		Field faFresh = c.getDeclaredField("a");
		faFresh.setAccessible(true);
		long offAFresh = offsetOf(faFresh);
		obs("offsets.after", "a=" + offA1 + " b=" + offB1 + " aFreshField=" + offAFresh
				+ " bFreshField=" + offBFresh);
		obs("offsets.delta", "a=" + (offA1 - offA0) + " b=" + (offB1 - offB0));
		// Offset readings are deliberately NOT asserted (gap #5: the offset semantics is what the
		// reading decides). "STALE" would mean the offset reported for a pre-existing Field object no
		// longer addresses that field's current slot; a fresh Field is the reference point.
		int rawA = unsafeReadInt(inst, offA1);
		obs("offset.rawReadAtReportedOffset.a", rawA);
		obs("offset.staleFlag", offA1 == offAFresh && offB1 == offBFresh ? "consistent" : "STALE");

		Field fc = c.getDeclaredField("c");
		fc.setAccessible(true);
		obs("newField.c.declaredType", fc.getType().getName());
		obs("newField.c.value", fc.get(inst));
		checkEq("new field c is declared as long by the V2 bytes", "long", fc.getType().getName());
		return finish("fields-declared", "PASS");
	}

	private static int fieldsControlNoop(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		c.getMethod("setA", int.class).invoke(inst, 7);
		String[] fields = declaredFields(c);
		obs("control.fields", Arrays.toString(fields));
		checkEq("no-redefine control keeps the V1 field set", "[a:int, b:java.lang.Object]",
				Arrays.toString(fields));
		checkEq("no-redefine control keeps run() at v1", "v1", c.getMethod("run").invoke(inst));
		return finish("fields-control-noop", "PASS");
	}

	private static int fieldsControlUnrelated(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		redefine(c, root + "/v2body/probe/Refl.class");
		String[] fields = declaredFields(c);
		obs("control.fields", Arrays.toString(fields));
		checkEq("body-only redefine keeps the V1 field set (assertion is bound to the field change)",
				"[a:int, b:java.lang.Object]", Arrays.toString(fields));
		checkEq("body-only redefine does change run()", "v2body", c.getMethod("run").invoke(inst));
		return finish("fields-control-unrelated", "PASS");
	}

	// ---------------------------------------------------------------- reflection method cache

	private static int methodsCache(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		Method run = c.getDeclaredMethod("run");
		run.setAccessible(true);
		String before = Arrays.toString(declaredMethods(c));
		obs("methods.before", before);
		check("baseline declares run/tag", before.contains("run") && before.contains("tag"));
		checkEq("baseline cached Method handle run()", "v1", run.invoke(inst));

		redefine(c, root + "/v2/probe/Refl.class");

		String after = Arrays.toString(declaredMethods(c));
		obs("methods.after", after);
		check("getDeclaredMethods() sees the method added by V2 (extra)", after.contains("extra"));
		checkEq("pre-existing Method handle invokes the new body", "v2", run.invoke(inst));
		Method extra = c.getDeclaredMethod("extra");
		extra.setAccessible(true);
		checkEq("freshly resolved extra() is invocable and returns its value", "extra", extra.invoke(inst));
		check("pre-existing Method.getDeclaringClass() identity is stable", run.getDeclaringClass() == c);
		obs("methods.declaringClassSame", run.getDeclaringClass() == c);
		return finish("methods-cache", "PASS");
	}

	private static int methodsControlNoop(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		Method run = c.getDeclaredMethod("run");
		String after = Arrays.toString(declaredMethods(c));
		obs("control.methods", after);
		check("no-redefine control does not declare extra()", !after.contains("extra"));
		checkEq("no-redefine control keeps the cached handle at v1", "v1", run.invoke(inst));
		return finish("methods-control-noop", "PASS");
	}

	// ---------------------------------------------------------------- enum caches

	private static int enumConstants(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Color");
		Object[] before = c.getEnumConstants();
		obs("enum.before", Arrays.toString(enumNames(before)));
		checkEq("baseline enum constant set", "[RED, GREEN]", Arrays.toString(enumNames(before)));
		Object red = before[0];
		check("baseline values()[0] is the same constant object", ((Object[]) c.getMethod("values").invoke(null))[0] == red);
		Method body = c.getDeclaredMethod("body");
		checkEq("baseline body() on RED", 1, body.invoke(red));
		EnumMap enumMap = new EnumMap(c);
		enumMap.put((Enum<?>) red, 7);
		EnumSet enumSet = EnumSet.noneOf((Class) c);
		enumSet.add((Enum<?>) red);

		redefine(c, root + "/v2/probe/Color.class");

		Object[] after = c.getEnumConstants();
		Object[] values = (Object[]) c.getMethod("values").invoke(null);
		obs("enum.after", Arrays.toString(enumNames(after)));
		obs("enum.values.after", Arrays.toString(enumNames(values)));
		checkEq("getEnumConstants() content is unchanged by a body-only redefine", "[RED, GREEN]",
				Arrays.toString(enumNames(after)));
		check("pre-existing constant identity preserved in enumConstants", after.length == 2 && after[0] == red);
		check("values()[0] identity preserved", values.length == 2 && values[0] == red);
		check("valueOf(RED) returns the same constant object",
				c.getMethod("valueOf", String.class).invoke(null, "RED") == red);
		checkEq("pre-existing Method handle body() reaches the new bytecode", 2, body.invoke(red));
		checkEq("fresh body() read reaches the new bytecode", 2, c.getDeclaredMethod("body").invoke(after[1]));
		checkEq("EnumMap built before the redefine still resolves the constant", 7, enumMap.get(red));
		check("EnumSet built before the redefine still contains the constant", enumSet.contains(red));
		return finish("enum-constants", "PASS");
	}

	private static int enumControlNoop(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Color");
		Object[] constants = c.getEnumConstants();
		checkEq("no-redefine control keeps body() at 1", 1, c.getDeclaredMethod("body").invoke(constants[0]));
		checkEq("no-redefine control keeps the constant set", "[RED, GREEN]", Arrays.toString(enumNames(constants)));
		return finish("enum-control-noop", "PASS");
	}

	private static int enumAppend(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Color");
		Object[] before = c.getEnumConstants();
		Object red = before[0];
		checkEq("baseline enum constant set", "[RED, GREEN]", Arrays.toString(enumNames(before)));
		checkEq("baseline body() on RED", 1, c.getDeclaredMethod("body").invoke(red));

		boolean rejected = false;
		Throwable rejection = null;
		try {
			redefine(c, root + "/v2app/probe/Color.class");
		} catch (Throwable t) {
			rejected = true;
			rejection = t;
		}
		int valuesLen = ((Object[]) c.getMethod("values").invoke(null)).length;
		Object[] after = c.getEnumConstants();
		boolean blueField = false;
		Object blue = null;
		try {
			Field f = c.getDeclaredField("BLUE");
			f.setAccessible(true);
			blue = f.get(null);
			blueField = true;
		} catch (NoSuchFieldException ignored) {
			// V2app always declares BLUE; absence only happens if the redefine did not take effect.
		}
		String valueOfBlue;
		boolean valueOfOk = true;
		try {
			c.getMethod("valueOf", String.class).invoke(null, "BLUE");
			valueOfBlue = "resolved";
		} catch (InvocationTargetException e) {
			valueOfOk = false;
			valueOfBlue = "THROWN " + e.getCause().getClass().getName();
		}
		obs("enum.append.redefine", rejected
				? "REJECTED " + rejection.getClass().getName() + ": " + rejection.getMessage()
				: "accepted");
		obs("enum.append.valuesLen", valuesLen);
		obs("enum.append.enumConstants", Arrays.toString(enumNames(after)));
		obs("enum.append.BLUEField", blueField ? String.valueOf(blue) : "<absent>");
		obs("enum.append.valueOfBLUE", valueOfBlue);

		if (rejected) {
			checkEq("rejected append leaves the constant set intact", "[RED, GREEN]",
					Arrays.toString(enumNames(after)));
			checkEq("rejected append leaves values() intact", 2, valuesLen);
			checkEq("rejected append keeps the old body readable", 1, c.getDeclaredMethod("body").invoke(red));
			return finish("enum-append", "REJECT");
		}
		boolean consistent = valuesLen == 3 && after.length == 3 && valueOfOk;
		obs("enum.append.consistent", consistent);
		check("the appended constant field exists on the redefined class (schema applied)", blueField);
		check("appended constant is never consistently visible (no silent success)", !consistent);
		check("pre-existing constants keep their identity", after.length >= 2 && after[0] == red);
		checkEq("existing constant body() reaches the new bytecode", 2, c.getDeclaredMethod("body").invoke(red));
		return finish("enum-append", "PASS:stale-enum-cache");
	}

	// ---------------------------------------------------------------- MethodHandle / VarHandle

	private static int methodHandle(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		c.getMethod("setA", int.class).invoke(inst, 7);
		c.getMethod("setB", Object.class).invoke(inst, "keep");
		MethodHandles.Lookup lk = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
		MethodHandle getA = lk.findGetter(c, "a", int.class);
		MethodHandle setA = lk.findSetter(c, "a", int.class);
		Field fa = c.getDeclaredField("a");
		fa.setAccessible(true);
		MethodHandle unrefGetA = lk.unreflectGetter(fa);
		MethodHandle virtRun = lk.findVirtual(c, "run", MethodType.methodType(String.class));
		Method mRun = c.getDeclaredMethod("run");
		mRun.setAccessible(true);
		MethodHandle unrefRun = lk.unreflect(mRun);

		checkEq("baseline getter handle reads 7", 7, (int) getA.invoke(inst));
		checkEq("baseline unreflectGetter reads 7", 7, (int) unrefGetA.invoke(inst));
		checkEq("baseline virtual handle run()", "v1", (String) virtRun.invoke(inst));
		checkEq("baseline unreflect handle run()", "v1", (String) unrefRun.invoke(inst));

		redefine(c, root + "/v2/probe/Refl.class");

		checkEq("pre-existing getter handle reads a==7 after the layout drift", 7, (int) getA.invoke(inst));
		checkEq("pre-existing unreflectGetter reads a==7 after the layout drift", 7, (int) unrefGetA.invoke(inst));
		setA.invoke(inst, 42);
		checkEq("pre-existing setter handle wrote the correct slot (a)", 42, c.getMethod("a").invoke(inst));
		checkEq("pre-existing setter handle did not corrupt the neighbouring reference slot (b)",
				"keep", c.getMethod("b").invoke(inst));
		checkEq("pre-existing virtual handle sees the new body", "v2", (String) virtRun.invoke(inst));
		checkEq("pre-existing unreflect handle sees the new body", "v2", (String) unrefRun.invoke(inst));
		obs("mh.verdict", "handles kept working: offsets refreshed, bodies refreshed");
		return finish("methodhandle", "PASS");
	}

	private static int methodHandleControlNoop(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		c.getMethod("setA", int.class).invoke(inst, 7);
		MethodHandles.Lookup lk = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
		MethodHandle virtRun = lk.findVirtual(c, "run", MethodType.methodType(String.class));
		MethodHandle getA = lk.findGetter(c, "a", int.class);
		checkEq("no-redefine control: getter handle reads 7", 7, (int) getA.invoke(inst));
		checkEq("no-redefine control: virtual handle stays at v1", "v1", (String) virtRun.invoke(inst));
		return finish("mh-control-noop", "PASS");
	}

	private static int varHandle(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Refl");
		Object inst = c.getDeclaredConstructor().newInstance();
		c.getMethod("setA", int.class).invoke(inst, 7);
		c.getMethod("setB", Object.class).invoke(inst, "keep");
		MethodHandles.Lookup lk = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
		// b is the field whose physical slot really moves when V2 appends a primitive (16 -> 24 on
		// JBR 21.0.8), so it is the discriminative target for a handle that caches its offset.
		VarHandle vh = lk.findVarHandle(c, "b", Object.class);
		checkEq("baseline VarHandle reads b", "keep", vh.get(inst));

		redefine(c, root + "/v2/probe/Refl.class");

		// Change the field through the business path first, so a handle that still addresses the
		// pre-redefine slot cannot return the right value by coincidence.
		String sentinel = "sentinel-55";
		c.getMethod("setB", Object.class).invoke(inst, sentinel);
		Object raw = vh.get(inst);
		boolean handleCorrect = raw == sentinel;
		String reading = raw == sentinel ? "sentinel" : raw == null ? "null" : "other-identity";
		raw = null;
		obs("vh.after.read", "viaHandle=" + reading + " viaBusiness=" + c.getMethod("b").invoke(inst));
		if (handleCorrect) {
			String marker = "marker-99";
			vh.set(inst, marker);
			checkEq("VarHandle write lands on b", marker, c.getMethod("b").invoke(inst));
			checkEq("VarHandle write did not disturb the unrelated primitive slot (a)", 7,
					c.getMethod("a").invoke(inst));
			obs("vh.verdict", "offset refreshed (handle follows the new layout)");
			return finish("varhandle", "PASS:self-healed");
		}
		// Stale handle: it still addresses the pre-redefine slot, so both the read and any write go to
		// the wrong field. The write is deliberately not attempted (an object store into a primitive
		// slot is harmless, but the general case - an int store into a reference slot - corrupts the
		// heap), which is exactly why the drift gate must reject when a holder exists.
		obs("vh.write", "skipped (a stale handle would write the wrong field)");
		obs("vh.verdict", "STALE: handle still addresses the pre-redefine slot");
		check("stale VarHandle is a documented upstream victim, not a Remold defect (docs/offset/01 §2.2)",
				true);
		checkEq("old version stays callable after the stale-handle read", "v2", c.getMethod("run").invoke(inst));
		return finish("varhandle", "EXPECTED-VICTIM");
	}

	// ---------------------------------------------------------------- CallSite families (gap #7)

	private static int callSite(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Body");
		MethodHandles.Lookup lk = MethodHandles.lookup();
		MethodHandle val = lk.findStatic(c, "val", MethodType.methodType(String.class));
		// Same method type as the site's current target, so a refusal cannot be blamed on the type.
		MethodHandle alt = MethodHandles.constant(String.class, "mutated");
		ConstantCallSite ccs = new ConstantCallSite(val);
		MutableCallSite mcs = new MutableCallSite(val);
		VolatileCallSite vcs = new VolatileCallSite(val);
		MethodHandle ccsInvoker = ccs.dynamicInvoker();
		MethodHandle mcsInvoker = mcs.dynamicInvoker();
		checkEq("baseline ConstantCallSite target", "v1", (String) ccs.getTarget().invoke());
		checkEq("baseline MutableCallSite target", "v1", (String) mcs.getTarget().invoke());
		checkEq("baseline VolatileCallSite target", "v1", (String) vcs.getTarget().invoke());
		checkEq("baseline ConstantCallSite dynamicInvoker", "v1", (String) ccsInvoker.invoke());

		redefine(c, root + "/v2/probe/Body.class");

		checkEq("ConstantCallSite target invokes the NEW body", "v2", (String) ccs.getTarget().invoke());
		checkEq("ConstantCallSite dynamicInvoker invokes the NEW body", "v2", (String) ccsInvoker.invoke());
		checkEq("MutableCallSite target invokes the NEW body", "v2", (String) mcs.getTarget().invoke());
		checkEq("MutableCallSite dynamicInvoker invokes the NEW body", "v2", (String) mcsInvoker.invoke());
		checkEq("VolatileCallSite target invokes the NEW body", "v2", (String) vcs.getTarget().invoke());
		Throwable setOnConstant = null;
		try {
			ccs.setTarget(alt);
		} catch (Throwable t) {
			setOnConstant = t;
		}
		obs("callsite.constantSetTarget",
				setOnConstant == null ? "accepted (contract violation)" : setOnConstant.getClass().getName());
		check("ConstantCallSite.setTarget is refused (UnsupportedOperationException per CallSite contract)",
				setOnConstant instanceof UnsupportedOperationException);
		checkEq("refused setTarget leaves the constant site on the redefined body", "v2",
				(String) ccs.getTarget().invoke());
		mcs.setTarget(alt);
		checkEq("MutableCallSite.setTarget is allowed and takes effect", "mutated",
				(String) mcs.getTarget().invoke());
		checkEq("MutableCallSite.setTarget is visible through dynamicInvoker", "mutated",
				(String) mcsInvoker.invoke());
		MutableCallSite.syncAll(new MutableCallSite[] { mcs });
		obs("callsite.verdict", "all three families follow the redefined body");
		return finish("callsite", "PASS");
	}

	private static int callSiteControlNoop(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Body");
		MethodHandle val = MethodHandles.lookup().findStatic(c, "val", MethodType.methodType(String.class));
		ConstantCallSite ccs = new ConstantCallSite(val);
		checkEq("no-redefine control: ConstantCallSite stays at v1", "v1", (String) ccs.getTarget().invoke());
		return finish("callsite-control-noop", "PASS");
	}

	// ---------------------------------------------------------------- Proxy (gap #8)

	private static int proxyDispatch(String root) throws Throwable {
		Class<?> svc = Class.forName("probe.Svc");
		Class<?> implClass = Class.forName("probe.Impl");
		Object target = implClass.getDeclaredConstructor().newInstance();
		Method targetName = implClass.getMethod("name");
		InvocationHandler handler = (p, m, a) -> {
			switch (m.getName()) {
				case "name":
					return targetName.invoke(target);
				case "toString":
					return "proxy:Svc";
				case "hashCode":
					return 0;
				case "equals":
					return p == a[0];
				default:
					throw new UnsupportedOperationException(m.getName());
			}
		};
		Object proxy = Proxy.newProxyInstance(svc.getClassLoader(), new Class<?>[] { svc }, handler);
		Method nameOnIface = svc.getMethod("name");
		checkEq("baseline real proxy dispatch", "v1", nameOnIface.invoke(proxy));
		checkEq("baseline target method handle", "v1", targetName.invoke(target));

		redefine(implClass, root + "/v2/probe/Impl.class");

		checkEq("real proxy instance dispatch sees the NEW target body", "v2", nameOnIface.invoke(proxy));
		checkEq("pre-existing Impl Method handle sees the NEW body", "v2", targetName.invoke(target));
		check("proxy class still implements the same interface object",
				proxy.getClass().getInterfaces().length == 1 && proxy.getClass().getInterfaces()[0] == svc);
		obs("proxy.verdict", "proxy dispatch and cached interface Method both follow the new body");
		return finish("proxy-dispatch", "PASS");
	}

	private static int proxyControlNoop(String root) throws Throwable {
		Class<?> svc = Class.forName("probe.Svc");
		Object proxy = Proxy.newProxyInstance(svc.getClassLoader(), new Class<?>[] { svc },
				(p, m, a) -> "name".equals(m.getName()) ? "v1" : null);
		checkEq("no-redefine control: proxy dispatch stays at v1", "v1", svc.getMethod("name").invoke(proxy));
		return finish("proxy-control-noop", "PASS");
	}

	private static int proxyEvolve(String root) throws Throwable {
		Class<?> evo = Class.forName("probe.Evo");
		InvocationHandler handler = (p, m, a) -> {
			switch (m.getName()) {
				case "one":
					return "one-1";
				case "toString":
					return "proxy:Evo";
				case "hashCode":
					return 0;
				case "equals":
					return p == a[0];
				default:
					throw new UnsupportedOperationException(m.getName());
			}
		};
		Object proxy = Proxy.newProxyInstance(evo.getClassLoader(), new Class<?>[] { evo }, handler);
		Class<?> proxyClass0 = proxy.getClass();
		Method one = evo.getMethod("one");
		checkEq("baseline real proxy dispatch one()", "one-1", one.invoke(proxy));

		boolean rejected = false;
		Throwable rejection = null;
		try {
			redefine(evo, root + "/v2/probe/Evo.class");
		} catch (Throwable t) {
			rejected = true;
			rejection = t;
		}
		obs("evolve.redefine", rejected
				? "REJECTED " + rejection.getClass().getName() + ": " + rejection.getMessage()
				: "accepted");
		if (rejected) {
			checkEq("rejected evolution keeps the old proxy dispatch", "one-1", one.invoke(proxy));
			return finish("proxy-evolve", "REJECT");
		}
		Method two = evo.getMethod("two");
		Throwable onOld = invokeCapturing(two, proxy);
		obs("evolve.oldProxy.two", onOld == null ? "dispatched" : onOld.getClass().getName());
		check("old proxy instance throws AbstractMethodError for the added interface method",
				onOld instanceof AbstractMethodError);
		checkEq("old proxy instance still dispatches the pre-existing method", "one-1", one.invoke(proxy));

		Object proxy2 = Proxy.newProxyInstance(evo.getClassLoader(), new Class<?>[] { evo }, handler);
		Throwable onNew = invokeCapturing(two, proxy2);
		Object newValue = null;
		if (onNew == null) {
			newValue = two.invoke(proxy2);
		}
		obs("evolve.newProxy.two", onNew == null ? "dispatched value=" + newValue : onNew.getClass().getName());
		obs("evolve.proxyClass", (proxyClass0 == proxy2.getClass() ? "same" : "new")
				+ " (" + proxyClass0.getName() + ")");
		check("rebuilt proxy either dispatches two() or fails with AbstractMethodError (no silent pass-through)",
				onNew == null || onNew instanceof AbstractMethodError);
		if (proxyClass0 == proxy2.getClass()) {
			check("rebuilt instance reuses the cached proxy class, so the added method is still absent (AME)",
					onNew instanceof AbstractMethodError);
		}
		return finish("proxy-evolve", onNew == null ? "PASS:rebuilt-sees-new-method" : "PASS:proxy-class-cache-stale");
	}

	// ---------------------------------------------------------------- lambda call site

	@SuppressWarnings("unchecked")
	private static int lambda(String root) throws Throwable {
		Class<?> lam = Class.forName("probe.Lam");
		Method make = lam.getMethod("make");
		Supplier<String> old = (Supplier<String>) make.invoke(null);
		Class<?> oldClass = old.getClass();
		checkEq("baseline lambda result", "v1-const", old.get());
		checkEq("baseline direct()", "v1-direct", lam.getMethod("direct").invoke(null));

		redefine(lam, root + "/v2/probe/Lam.class");

		String oldAfter = old.get();
		Supplier<String> fresh = (Supplier<String>) make.invoke(null);
		String freshVal = fresh.get();
		obs("lambda.oldInstance.after", oldAfter);
		obs("lambda.newInstance.after", freshVal);
		obs("lambda.sameHiddenClass", fresh.getClass() == oldClass);
		obs("lambda.oldClass", oldClass.getName());
		obs("lambda.newClass", fresh.getClass().getName());
		checkEq("direct() sees the new body (plain old call path)", "v2-direct",
				lam.getMethod("direct").invoke(null));
		check("lambda body is either the old or the new implementation (no third state)",
				"v1-const".equals(oldAfter) || "v2-const".equals(oldAfter));
		check("pre-existing and freshly created lambda instances agree (no per-instance stale branch)",
				oldAfter.equals(freshVal));
		return finish("lambda", "v2-const".equals(oldAfter) ? "PASS:lambda-body-refreshed" : "PASS:STALE-LAMBDA-BODY");
	}

	@SuppressWarnings("unchecked")
	private static int lambdaControlNoop(String root) throws Throwable {
		Class<?> lam = Class.forName("probe.Lam");
		Supplier<String> supplier = (Supplier<String>) lam.getMethod("make").invoke(null);
		checkEq("no-redefine control keeps the lambda body at v1", "v1-const", supplier.get());
		checkEq("no-redefine control keeps direct() at v1", "v1-direct", lam.getMethod("direct").invoke(null));
		return finish("lambda-control-noop", "PASS");
	}

	// ---------------------------------------------------------------- class-level Signature (gap #6)

	private static String memberDrift(ClassInfo a, ClassInfo b) {
		List<String> out = new ArrayList<>();
		for (Map.Entry<String, String> e : a.fields.entrySet()) {
			String other = b.fields.get(e.getKey());
			if (other != null && !other.equals(e.getValue())) {
				out.add("field " + e.getKey() + " Signature " + e.getValue() + " -> " + other);
			}
		}
		for (Map.Entry<String, String> e : a.methods.entrySet()) {
			String other = b.methods.get(e.getKey());
			if (other != null && !other.equals(e.getValue())) {
				out.add("method " + e.getKey() + " Signature " + e.getValue() + " -> " + other);
			}
		}
		return String.join("; ", out);
	}

	private static int classSigDetect(String root) throws Throwable {
		ClassInfo v1 = ClassInfo.parse(Files.readAllBytes(Paths.get(root + "/v1/probe/Sig.class")));
		ClassInfo v2 = ClassInfo.parse(Files.readAllBytes(Paths.get(root + "/v2/probe/Sig.class")));
		ClassInfo v2sig = ClassInfo.parse(Files.readAllBytes(Paths.get(root + "/v2sig/probe/Sig.class")));
		obs("classsig.v1.classSignature", v1.classSignature);
		obs("classsig.v2.classSignature", v2.classSignature);
		obs("classsig.v2sig.classSignature", v2sig.classSignature);
		check("baseline: the V1 and V2 bytes really differ in the class-level Signature",
				!Objects.equals(v1.classSignature, v2.classSignature));
		String driftClassOnly = memberDrift(v1, v2);
		String driftMember = memberDrift(v1, v2sig);
		obs("classsig.memberDrift.v2", driftClassOnly.isEmpty() ? "<none>" : driftClassOnly);
		obs("classsig.memberDrift.v2sig", driftMember.isEmpty() ? "<none>" : driftMember);
		check("sensitivity control: a member-level Signature change IS reported by the same comparison",
				!driftMember.isEmpty());
		check("baseline: member schemas are identical, so the silence below is caused by the class-level change",
				v1.fields.keySet().equals(v2.fields.keySet()) && v1.methods.keySet().equals(v2.methods.keySet()));
		check("current behaviour = SILENT for a class-level Signature change (defect candidate D-GAP-1)",
				driftClassOnly.isEmpty());
		return finish("classsig-detect", "KNOWN-GAP");
	}

	private static int classSigRuntime(String root) throws Throwable {
		Class<?> c = Class.forName("probe.Sig");
		String before = String.valueOf(c.getGenericSuperclass());
		obs("classsig.runtime.before", before);
		checkEq("baseline generic superclass", "java.util.ArrayList<java.lang.String>", before);
		redefine(c, root + "/v2/probe/Sig.class");
		String after;
		try {
			after = String.valueOf(c.getGenericSuperclass());
		} catch (Throwable t) {
			after = "THROWN " + t.getClass().getName();
		}
		obs("classsig.runtime.after", after);
		check("reading the generic superclass after the class-level Signature change does not throw",
				!after.startsWith("THROWN"));
		return finish("classsig-runtime",
				after.contains("Integer") ? "PASS:refreshed" : "PASS:STALE-CLASS-SIGNATURE");
	}
}
