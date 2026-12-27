package remold.vcs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import remold.RemoldAgent;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R02 regression lock: VCS revert must resolve target classes by exact
 * {@code (loaderScope, internalName)} rather than bare class name.
 *
 * <p>When two independent {@link ClassLoader}s define the same class name {@code p.Foo},
 * reverting loader A must never redefine loader B's class or clobber loader B's agent caches,
 * even when loader B's class appears first in {@code Instrumentation.getAllLoadedClasses()}.
 * When loader A's class is absent from loaded classes, revert must fail-closed before calling
 * {@code redefineClasses} on any class.</p>
 */
class VcsRevertLoaderIsolationTest {

	private static final String FOO_INTERNAL = "p/Foo";
	private static final String FOO_DOT = "p.Foo";
	private static final String BAR_INTERNAL = "p/Bar";
	private static final String BAR_DOT = "p.Bar";

	private Instrumentation savedInstrumentation;
	private String savedRevertProp;

	@BeforeEach
	void setUp() throws Exception {
		savedInstrumentation = RemoldAgent.getInstrumentation();
		savedRevertProp = System.getProperty("remold.vcs.revert");
		System.setProperty("remold.vcs.revert", "true");
		resetState();
	}

	@AfterEach
	void tearDown() throws Exception {
		setInstrumentation(savedInstrumentation);
		if (savedRevertProp == null) {
			System.clearProperty("remold.vcs.revert");
		} else {
			System.setProperty("remold.vcs.revert", savedRevertProp);
		}
		resetState();
	}

	private static void resetState() throws Exception {
		ChangesetLog.INSTANCE.reset();
		AlignmentMetaStore.INSTANCE.reset();
		GenerationalFieldLedger.INSTANCE.reset();
		RemoldAgent.bytecodeCache.remove(FOO_DOT);
		RemoldAgent.bytecodeCache.remove(BAR_DOT);
		removeSourceBytecode(FOO_DOT);
		removeSourceBytecode(BAR_DOT);
		clearInventedSlots();
	}

	/**
	 * R02 EFF0 path: loaderA and loaderB both define p.Foo; only loaderA has VCS history where
	 * p.Foo was first modified at seq 2 (EFF0 target when reverting to seq 1).
	 * Even when loaderB's p.Foo appears FIRST in getAllLoadedClasses(), revert must redefine ONLY
	 * loaderA's p.Foo and preserve loaderB's caches.
	 */
	@Test
	void revertEff0PicksMatchingLoaderEvenWhenOtherLoaderAppearsFirst() throws Exception {
		FixtureLoader loaderA = new FixtureLoader("loaderA");
		FixtureLoader loaderB = new FixtureLoader("loaderB");
		byte[] foo1 = classBytes(FOO_INTERNAL, 1);
		byte[] foo2 = classBytes(FOO_INTERNAL, 2);
		byte[] foo9 = classBytes(FOO_INTERNAL, 9);
		byte[] bar1 = classBytes(BAR_INTERNAL, 1);
		byte[] bar2 = classBytes(BAR_INTERNAL, 2);

		Class<?> classA = loaderA.define(FOO_DOT, foo2);
		Class<?> classB = loaderB.define(FOO_DOT, foo9);
		Class<?> barA = loaderA.define(BAR_DOT, bar1);
		assertNotSame(classA, classB);
		assertEquals(2, invokeVal(classA), "precondition: loaderA p.Foo is v2");
		assertEquals(9, invokeVal(classB), "precondition: loaderB p.Foo is v9");

		long scopeA = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderA);
		long scopeB = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderB);
		assertTrue(scopeA != scopeB, "precondition: distinct loaders have distinct scopes");

		// Seq 1 in scopeA: only p/Bar modified.
		commitGeneration(loaderA, scopeA, "r1", BAR_INTERNAL, bar1, bar2);
		// Seq 2 in scopeA: p/Foo first modified (Eff_0 = foo1 -> foo2).
		commitGeneration(loaderA, scopeA, "r2", FOO_INTERNAL, foo1, foo2);

		// LoaderB owns the shared name-keyed caches & its own scope-keyed invented slots with v9 state.
		RemoldAgent.recordRuntimeBytecode(FOO_DOT, foo9);
		recordSourceBytecode(FOO_DOT, foo9);
		putInventedSlots(scopeA, FOO_DOT, Set.of("lambda$a$0"));
		putInventedSlots(scopeB, FOO_DOT, Set.of("lambda$b$9"));
		recordExternalDiskBaseline(FOO_DOT, foo9);
		long diskHashB = recordedDiskBaseline(FOO_DOT);

		// Deliberately place loaderB's p.Foo FIRST in allLoadedClasses.
		RecordingInstrumentation rec = new RecordingInstrumentation(classB, classA, barA);
		setInstrumentation(rec.proxy());

		String summary = RemoldAgent.revertTo(1L);
		assertTrue(summary.contains("scope=" + scopeA), "revert summary must report scopeA: " + summary);
		assertEquals(1, rec.redefineCalls.size(), "exactly one redefineClasses batch for scopeA");
		assertEquals(1, rec.redefineCalls.get(0).length, "only p.Foo changed in (1, 2]");
		ClassDefinition applied = rec.redefineCalls.get(0)[0];
		assertSame(classA, applied.getDefinitionClass(),
		 "revert MUST redefine loaderA's p.Foo, NEVER loaderB's p.Foo");
		assertArrayEquals(foo1, applied.getDefinitionClassFile(),
		 "loaderA's p.Foo must receive its Eff_0 bytes (v1)");

		// Verify loaderB's caches were not clobbered.
		assertEquals(Set.of("lambda$b$9"), lookupInventedSlots(scopeB, FOO_DOT),
		 "loaderB's invented slots must not be removed or overwritten by loaderA's revert");
		assertArrayEquals(foo9, RemoldAgent.getRuntimeBytecode(FOO_DOT),
		 "loaderB's runtime bytecode cache entry must not be clobbered by loaderA's revert");
		assertArrayEquals(foo9, RemoldAgent.getSourceBytecode(FOO_DOT),
		 "loaderB's source bytecode cache entry must not be clobbered by loaderA's revert");
		assertEquals(diskHashB, recordedDiskBaseline(FOO_DOT),
		 "loaderB's disk hash baseline must not be clobbered by loaderA's revert");
	}

	/**
	 * R02 GENERATION path: loaderA has two generations for p.Foo (seq 1 -> foo1, seq 2 -> foo2);
	 * loaderB also defines p.Foo (v9) and appears FIRST in getAllLoadedClasses().
	 * Reverting to seq 1 must pick loaderA's class and switch loaderA's working head to foo1.
	 */
	@Test
	void revertGenerationPicksMatchingLoaderEvenWhenOtherLoaderAppearsFirst() throws Exception {
		FixtureLoader loaderA = new FixtureLoader("loaderA");
		FixtureLoader loaderB = new FixtureLoader("loaderB");
		byte[] foo0 = classBytes(FOO_INTERNAL, 0);
		byte[] foo1 = classBytes(FOO_INTERNAL, 1);
		byte[] foo2 = classBytes(FOO_INTERNAL, 2);
		byte[] foo9 = classBytes(FOO_INTERNAL, 9);

		Class<?> classA = loaderA.define(FOO_DOT, foo2);
		Class<?> classB = loaderB.define(FOO_DOT, foo9);
		long scopeA = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderA);
		long scopeB = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderB);
		assertTrue(scopeA != scopeB);

		commitGeneration(loaderA, scopeA, "r1", FOO_INTERNAL, foo0, foo1);
		commitGeneration(loaderA, scopeA, "r2", FOO_INTERNAL, foo1, foo2);

		RecordingInstrumentation rec = new RecordingInstrumentation(classB, classA);
		setInstrumentation(rec.proxy());

		String summary = RemoldAgent.revertTo(1L);
		assertTrue(summary.contains("scope=" + scopeA), "revert must succeed for scopeA: " + summary);
		assertEquals(1, rec.redefineCalls.size());
		assertEquals(1, rec.redefineCalls.get(0).length);
		assertSame(classA, rec.redefineCalls.get(0)[0].getDefinitionClass(),
		 "revert must redefine loaderA's p.Foo even though loaderB's p.Foo appeared first");
		assertArrayEquals(foo1, rec.redefineCalls.get(0)[0].getDefinitionClassFile());
		assertEquals(ChangesetLog.effSha256(foo1),
		 AlignmentMetaStore.INSTANCE.head(loaderA, FOO_INTERNAL).jvmEffSha256,
		 "loaderA's working head must switch back to seq 1");
	}

	/**
	 * R02 fail-closed: loaderA's p.Foo is ABSENT from getAllLoadedClasses() while loaderB's
	 * same-named p.Foo IS present. Revert must fail-closed in Phase 1 with ZERO redefineClasses
	 * calls (even for other loaded classes like p.Bar in the same scope) and no forward commit.
	 */
	@Test
	void revertFailsClosedWhenTargetLoaderClassMissingEvenIfOtherLoaderHasSameName() throws Exception {
		FixtureLoader loaderA = new FixtureLoader("loaderA");
		FixtureLoader loaderB = new FixtureLoader("loaderB");
		byte[] foo1 = classBytes(FOO_INTERNAL, 1);
		byte[] foo2 = classBytes(FOO_INTERNAL, 2);
		byte[] foo9 = classBytes(FOO_INTERNAL, 9);
		byte[] bar0 = classBytes(BAR_INTERNAL, 0);
		byte[] bar1 = classBytes(BAR_INTERNAL, 1);
		byte[] bar2 = classBytes(BAR_INTERNAL, 2);

		Class<?> barA = loaderA.define(BAR_DOT, bar2);
		Class<?> classB = loaderB.define(FOO_DOT, foo9);
		long scopeA = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderA);

		// Seq 1: Bar -> bar1. Seq 2: Bar -> bar2 and Foo (EFF0=foo1 -> foo2).
		commitGeneration(loaderA, scopeA, "r1", BAR_INTERNAL, bar0, bar1);
		Map<String, Changeset.Entry> entries2 = new LinkedHashMap<>();
		entries2.put(BAR_INTERNAL, entry(BAR_INTERNAL, bar2, bar2));
		entries2.put(FOO_INTERNAL, entry(FOO_INTERNAL, foo2, foo2));
		AlignmentMetaStore.INSTANCE.commit(loaderA, BAR_INTERNAL, bar2, bar2, bar2,
		 Set.of(), Map.of(), Map.of(), 0, Map.of());
		AlignmentMetaStore.INSTANCE.commit(loaderA, FOO_INTERNAL, foo2, foo2, foo2,
		 Set.of(), Map.of(), Map.of(), 0, Map.of());
		ChangesetLog.INSTANCE.commit(scopeA, "r2", entries2, Changeset.Manifest.EMPTY, List.of(),
		 Changeset.currentAlgoVersion(), "", Changeset.PatchTiming.AFTER_COMMIT,
		 Map.of(FOO_INTERNAL, foo1), Map.of(BAR_INTERNAL, bar2, FOO_INTERNAL, foo2));

		// Only barA and loaderB's classB are loaded; loaderA's p.Foo is ABSENT.
		RecordingInstrumentation rec = new RecordingInstrumentation(barA, classB);
		setInstrumentation(rec.proxy());

		IllegalStateException refused = assertThrows(IllegalStateException.class,
		 () -> RemoldAgent.revertTo(1L),
		 "missing class in target scope must fail-closed even when another loader defines the same name");
		assertTrue(refused.getMessage().contains("NOT_REVERTABLE"),
		 "refusal must report NOT_REVERTABLE: " + refused.getMessage());
		assertEquals(0, rec.redefineCalls.size(),
		 "fail-closed refusal must happen BEFORE calling redefineClasses on any class");
		assertEquals(2L, ChangesetLog.INSTANCE.head(scopeA).orElseThrow().seq(),
		 "refused revert must not append a forward changeset");
	}

	/**
	 * R02 multi-scope contrast: when BOTH loaderA and loaderB have VCS history for p.Foo,
	 * reverting to seq 1 must apply loaderA's bytes to classA and loaderB's bytes to classB
	 * without swapping or skipping either loader.
	 */
	@Test
	void revertBothScopesAppliesEachLoadersOwnBytesToItsOwnClass() throws Exception {
		FixtureLoader loaderA = new FixtureLoader("loaderA");
		FixtureLoader loaderB = new FixtureLoader("loaderB");
		byte[] fooA0 = classBytes(FOO_INTERNAL, 10);
		byte[] fooA1 = classBytes(FOO_INTERNAL, 11);
		byte[] fooA2 = classBytes(FOO_INTERNAL, 12);
		byte[] fooB0 = classBytes(FOO_INTERNAL, 20);
		byte[] fooB1 = classBytes(FOO_INTERNAL, 21);
		byte[] fooB2 = classBytes(FOO_INTERNAL, 22);

		Class<?> classA = loaderA.define(FOO_DOT, fooA2);
		Class<?> classB = loaderB.define(FOO_DOT, fooB2);
		long scopeA = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderA);
		long scopeB = AlignmentMetaStore.INSTANCE.loaderScopeId(loaderB);

		commitGeneration(loaderA, scopeA, "a1", FOO_INTERNAL, fooA0, fooA1);
		commitGeneration(loaderA, scopeA, "a2", FOO_INTERNAL, fooA1, fooA2);
		commitGeneration(loaderB, scopeB, "b1", FOO_INTERNAL, fooB0, fooB1);
		commitGeneration(loaderB, scopeB, "b2", FOO_INTERNAL, fooB1, fooB2);

		// Place classB FIRST in allLoadedClasses so name-only lookup would collide both scopes onto classB.
		RecordingInstrumentation rec = new RecordingInstrumentation(classB, classA);
		setInstrumentation(rec.proxy());

		RemoldAgent.revertTo(1L);

		Map<Class<?>, byte[]> appliedByClass = new LinkedHashMap<>();
		for (ClassDefinition[] batch : rec.redefineCalls) {
			for (ClassDefinition def : batch) {
				appliedByClass.put(def.getDefinitionClass(), def.getDefinitionClassFile());
			}
		}
		assertEquals(2, appliedByClass.size(), "both loaderA and loaderB must be redefined");
		assertArrayEquals(fooA1, appliedByClass.get(classA), "loaderA must get fooA1");
		assertArrayEquals(fooB1, appliedByClass.get(classB), "loaderB must get fooB1");
	}

	// ------------------------------------------------------------ Helpers

	private static void commitGeneration(ClassLoader loader, long scope, String round,
	                                     String internalName, byte[] effBefore, byte[] effNow) {
		AlignmentMetaStore.INSTANCE.commit(loader, internalName, effNow, effNow, effNow,
		 Set.of(), Map.of(), Map.of(), 0, Map.of());
		Map<String, byte[]> before = new LinkedHashMap<>();
		if (effBefore != null) before.put(internalName, effBefore);
		ChangesetLog.INSTANCE.commit(scope, round, Map.of(internalName, entry(internalName, effNow, effNow)),
		 Changeset.Manifest.EMPTY, List.of(), Changeset.currentAlgoVersion(), "",
		 Changeset.PatchTiming.AFTER_COMMIT, before, Map.of(internalName, effNow));
	}

	private static Changeset.Entry entry(String internalName, byte[] raw, byte[] eff) {
		return new Changeset.Entry(internalName, ChangesetLog.effSha256(raw),
		 ChangesetLog.effSha256(eff), Changeset.metaDigest(internalName, List.of(), Map.of(), Map.of(), 0));
	}

	private static int invokeVal(Class<?> clazz) throws Exception {
		return (Integer) clazz.getMethod("val").invoke(null);
	}

	private static byte[] classBytes(String internalName, int value) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();
		MethodVisitor val = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "val", "()I", null, null);
		val.visitCode();
		val.visitIntInsn(Opcodes.BIPUSH, value);
		val.visitInsn(Opcodes.IRETURN);
		val.visitMaxs(1, 0);
		val.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static void setInstrumentation(Instrumentation inst) throws Exception {
		Field field = RemoldAgent.class.getDeclaredField("inst");
		field.setAccessible(true);
		field.set(null, inst);
	}

	private static void recordSourceBytecode(String dotName, byte[] bytes) throws Exception {
		Method m = RemoldAgent.class.getDeclaredMethod("recordSourceBytecode", String.class, byte[].class);
		m.setAccessible(true);
		m.invoke(null, dotName, bytes);
	}

	private static void removeSourceBytecode(String dotName) throws Exception {
		Method m = RemoldAgent.class.getDeclaredMethod("removeSourceBytecode", String.class);
		m.setAccessible(true);
		m.invoke(null, dotName);
	}

	private static void recordExternalDiskBaseline(String dotName, byte[] bytes) throws Exception {
		Method m = RemoldAgent.class.getDeclaredMethod("recordExternalDiskBaseline", String.class, byte[].class);
		m.setAccessible(true);
		m.invoke(null, dotName, bytes);
	}

	private static long recordedDiskBaseline(String dotName) throws Exception {
		Method m = RemoldAgent.class.getDeclaredMethod("recordedDiskBaseline", String.class);
		m.setAccessible(true);
		return (Long) m.invoke(null, dotName);
	}

	private static void putInventedSlots(long scope, String dotName, Set<String> names) throws Exception {
		Field f = RemoldAgent.class.getDeclaredField("INVENTED_SLOTS");
		f.setAccessible(true);
		Object table = f.get(null);
		Method put = table.getClass().getDeclaredMethod("put", long.class, String.class, Set.class);
		put.setAccessible(true);
		put.invoke(table, scope, dotName, names);
	}

	@SuppressWarnings("unchecked")
	private static Set<String> lookupInventedSlots(long scope, String dotName) throws Exception {
		Field f = RemoldAgent.class.getDeclaredField("INVENTED_SLOTS");
		f.setAccessible(true);
		Object table = f.get(null);
		Method lookup = table.getClass().getDeclaredMethod("lookup", long.class, String.class);
		lookup.setAccessible(true);
		return (Set<String>) lookup.invoke(table, scope, dotName);
	}

	private static void clearInventedSlots() throws Exception {
		Field f = RemoldAgent.class.getDeclaredField("INVENTED_SLOTS");
		f.setAccessible(true);
		Object table = f.get(null);
		Method clear = table.getClass().getDeclaredMethod("clear");
		clear.setAccessible(true);
		clear.invoke(table);
	}

	private static final class FixtureLoader extends ClassLoader {
		FixtureLoader(String name) {
			super(name, VcsRevertLoaderIsolationTest.class.getClassLoader());
		}

		Class<?> define(String dotName, byte[] bytes) {
			return defineClass(dotName, bytes, 0, bytes.length);
		}
	}

	private static final class RecordingInstrumentation {
		private final Class<?>[] loaded;
		final List<ClassDefinition[]> redefineCalls = new ArrayList<>();

		RecordingInstrumentation(Class<?>... loaded) {
			this.loaded = loaded;
		}

		Instrumentation proxy() {
			InvocationHandler handler = (proxy, method, args) -> {
				String name = method.getName();
				if ("getAllLoadedClasses".equals(name)) {
					return Arrays.copyOf(loaded, loaded.length);
				}
				if ("redefineClasses".equals(name)) {
					ClassDefinition[] defs = (ClassDefinition[]) args[0];
					redefineCalls.add(Arrays.copyOf(defs, defs.length));
					return null;
				}
				if ("isRedefineClassesSupported".equals(name)) return true;
				if (method.getReturnType() == boolean.class) return false;
				if (method.getReturnType() == long.class) return 0L;
				return null;
			};
			return (Instrumentation) Proxy.newProxyInstance(
			 VcsRevertLoaderIsolationTest.class.getClassLoader(),
			 new Class<?>[]{Instrumentation.class}, handler);
		}
	}
}
