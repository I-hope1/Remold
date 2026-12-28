package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for {@link TwoPhaseCoordinator} transaction lifecycle and individual-fallback consistency:
 * <ul>
 *   <li>Individual-mode fallback must respect the {@code requested} scope so unchanged loaded hosts or
 *       unchanged loaded anonymous classes are not falsely rolled back as {@code ROLLED-BACK}.</li>
 *   <li>Two-phase {@code activeTransactions} selection must retain valid groups whose host was unchanged
 *       (not in {@code stageAOk}) so Stage C commits on success and rolls back cleanly on failure.</li>
 * </ul>
 */
class TwoPhaseCoordinatorEdgeCaseTest {

	private static final String HOST = "probe.twophase.EdgeHost";
	private static final String ANON = HOST + "$1";
	private static final String NEW_ANON = HOST + "$2";
	private static final String OTHER = "probe.twophase.OtherFailing";

	private final Instrumentation originalInstrumentation = RemoldAgent.getInstrumentation();

	@BeforeEach
	void clearBefore() {
		clearState();
	}

	@AfterEach
	void cleanup() {
		TwoPhaseCoordinator.STAGE_C_OPERATION = null;
		RemoldAgent.swapInstrumentationForTest(this.originalInstrumentation);
		clearState();
	}

	private static void clearState() {
		RemoldAgent.loadedClassesMap.remove(HOST);
		RemoldAgent.loadedClassesMap.remove(ANON);
		RemoldAgent.loadedClassesMap.remove(NEW_ANON);
		RemoldAgent.loadedClassesMap.remove(OTHER);
		RemoldAgent.bytecodeCache.remove(HOST);
		RemoldAgent.bytecodeCache.remove(ANON);
		RemoldAgent.bytecodeCache.remove(NEW_ANON);
		RemoldAgent.bytecodeCache.remove(OTHER);
		RemoldAgent.VM_POISONED_CLASSES.remove(HOST);
		RemoldAgent.VM_POISONED_CLASSES.remove(ANON);
		RemoldAgent.VM_POISONED_CLASSES.remove(OTHER);
		AnnotationTransformer.pendingAlignedClasses.clear();
	}

	@Test
	void individualFallbackCommitsUnchangedHostGroup() {
		FixtureLoader loader = new FixtureLoader(TwoPhaseCoordinatorEdgeCaseTest.class.getClassLoader());
		Class<?> host = loader.define(HOST, classBytes(HOST.replace('.', '/'), "java/lang/Object"));
		Class<?> anon = loader.define(ANON, classBytes(ANON.replace('.', '/'), HOST.replace('.', '/')));
		Class<?> other = loader.define(OTHER, classBytes(OTHER.replace('.', '/'), "java/lang/Object"));
		RemoldAgent.loadedClassesMap.put(HOST, host);
		RemoldAgent.loadedClassesMap.put(ANON, anon);
		RemoldAgent.loadedClassesMap.put(OTHER, other);

		// Bulk redefine fails; individual redefine fails only for OTHER.
		ScriptedInstrumentation inst = new ScriptedInstrumentation(
			defs -> defs.length > 1 || OTHER.equals(defs[0].getDefinitionClass().getName()));
		RemoldAgent.swapInstrumentationForTest(inst.proxy);

		byte[] newAnonBytes = classBytes(ANON.replace('.', '/'), HOST.replace('.', '/'));
		byte[] pendingNewBytes = classBytes(NEW_ANON.replace('.', '/'), "java/lang/Object");
		byte[] oldAnonBytes = classBytes(ANON.replace('.', '/'), "java/lang/Object");

		RemoldAgent.AlignmentTransaction tx = new RemoldAgent.AlignmentTransaction(HOST);
		tx.targetClasses.add(ANON);
		tx.pendingAdds.put(NEW_ANON, pendingNewBytes);
		tx.cacheUpdates.put(ANON, newAnonBytes);
		tx.pinOldBytes.put(ANON, oldAnonBytes);

		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		List<ClassDefinition> definitions = new ArrayList<>(List.of(
			new ClassDefinition(anon, newAnonBytes),
			new ClassDefinition(other, classBytes(OTHER.replace('.', '/'), "java/lang/Object"))));

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyRedefinitions(
			definitions, List.of(ANON, OTHER), List.of(tx), skips);

		assertTrue(outcome.successful().contains(ANON), "changed anon should succeed in individual fallback");
		assertTrue(outcome.rolledBack().isEmpty(), "unchanged loaded host must not cause ROLLED-BACK: " + outcome.rolledBack());
		assertTrue(tx.committed, "transaction with unchanged host must commit when its requested anon succeeds");
		assertNull(skips.get(HOST), "no ROLLED-BACK skip for unchanged host: " + skips.get(HOST));
		assertNull(skips.get(ANON), "no ROLLED-BACK skip for succeeded anon: " + skips.get(ANON));
		assertArrayEquals(newAnonBytes, RemoldAgent.bytecodeCache.get(ANON));
	}

	@Test
	void individualFallbackCommitsUnchangedAnonGroup() {
		FixtureLoader loader = new FixtureLoader(TwoPhaseCoordinatorEdgeCaseTest.class.getClassLoader());
		Class<?> host = loader.define(HOST, classBytes(HOST.replace('.', '/'), "java/lang/Object"));
		Class<?> anon = loader.define(ANON, classBytes(ANON.replace('.', '/'), HOST.replace('.', '/')));
		Class<?> other = loader.define(OTHER, classBytes(OTHER.replace('.', '/'), "java/lang/Object"));
		RemoldAgent.loadedClassesMap.put(HOST, host);
		RemoldAgent.loadedClassesMap.put(ANON, anon);
		RemoldAgent.loadedClassesMap.put(OTHER, other);

		ScriptedInstrumentation inst = new ScriptedInstrumentation(
			defs -> defs.length > 1 || OTHER.equals(defs[0].getDefinitionClass().getName()));
		RemoldAgent.swapInstrumentationForTest(inst.proxy);

		byte[] newHostBytes = classBytes(HOST.replace('.', '/'), "java/lang/Object");
		RemoldAgent.AlignmentTransaction tx = new RemoldAgent.AlignmentTransaction(HOST);
		tx.targetClasses.add(ANON);
		tx.cacheUpdates.put(HOST, newHostBytes);

		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		List<ClassDefinition> definitions = new ArrayList<>(List.of(
			new ClassDefinition(host, newHostBytes),
			new ClassDefinition(other, classBytes(OTHER.replace('.', '/'), "java/lang/Object"))));

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyRedefinitions(
			definitions, List.of(HOST, OTHER), List.of(tx), skips);

		assertTrue(outcome.successful().contains(HOST), "changed host should succeed in individual fallback");
		assertTrue(outcome.rolledBack().isEmpty(), "unchanged loaded anon must not cause ROLLED-BACK: " + outcome.rolledBack());
		assertTrue(tx.committed, "transaction with unchanged anon must commit when its requested host succeeds");
		assertNull(skips.get(HOST), "no ROLLED-BACK skip for succeeded host: " + skips.get(HOST));
		assertNull(skips.get(ANON), "no ROLLED-BACK skip for unchanged anon: " + skips.get(ANON));
	}

	@Test
	void individualFallbackStillRollsBackWhenRequestedAnonFails() {
		FixtureLoader loader = new FixtureLoader(TwoPhaseCoordinatorEdgeCaseTest.class.getClassLoader());
		Class<?> host = loader.define(HOST, classBytes(HOST.replace('.', '/'), "java/lang/Object"));
		Class<?> anon = loader.define(ANON, classBytes(ANON.replace('.', '/'), HOST.replace('.', '/')));
		RemoldAgent.loadedClassesMap.put(HOST, host);
		RemoldAgent.loadedClassesMap.put(ANON, anon);

		ScriptedInstrumentation inst = new ScriptedInstrumentation(
			defs -> defs.length > 1 || ANON.equals(defs[0].getDefinitionClass().getName()));
		RemoldAgent.swapInstrumentationForTest(inst.proxy);

		byte[] newHostBytes = classBytes(HOST.replace('.', '/'), "java/lang/Object");
		byte[] newAnonBytes = classBytes(ANON.replace('.', '/'), HOST.replace('.', '/'));
		byte[] pendingNewBytes = classBytes(NEW_ANON.replace('.', '/'), "java/lang/Object");
		byte[] pinnedOldBytes = classBytes(ANON.replace('.', '/'), "java/lang/Object");

		RemoldAgent.AlignmentTransaction tx = new RemoldAgent.AlignmentTransaction(HOST);
		tx.targetClasses.add(ANON);
		tx.pendingAdds.put(NEW_ANON, pendingNewBytes);
		tx.pinOldBytes.put(ANON, pinnedOldBytes);

		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		List<ClassDefinition> definitions = new ArrayList<>(List.of(
			new ClassDefinition(host, newHostBytes),
			new ClassDefinition(anon, newAnonBytes)));

		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyRedefinitions(
			definitions, List.of(HOST, ANON), List.of(tx), skips);

		assertFalse(tx.committed, "group with failed requested anon must roll back");
		assertTrue(outcome.rolledBack().contains(HOST) && outcome.rolledBack().contains(ANON),
			"both host and anon must be marked rolled back: " + outcome.rolledBack());
		assertTrue(skips.get(HOST) != null && skips.get(HOST).startsWith("ROLLED-BACK"),
			"host must carry ROLLED-BACK verdict: " + skips.get(HOST));
		assertFalse(AnnotationTransformer.pendingAlignedClasses.containsKey(NEW_ANON),
			"preRegistered pendingAdds must be removed on rollback");
		assertArrayEquals(pinnedOldBytes, AnnotationTransformer.pendingAlignedClasses.get(ANON),
			"old bytes must be pinned in pendingAlignedClasses on partial rollback");
	}

	@Test
	void applyTwoPhaseCommitsTransactionForUnchangedLoadedHost() {
		FixtureLoader loader = new FixtureLoader(TwoPhaseCoordinatorEdgeCaseTest.class.getClassLoader());
		Class<?> host = loader.define(HOST, classBytes(HOST.replace('.', '/'), "java/lang/Object"));
		Class<?> anon = loader.define(ANON, classBytes(ANON.replace('.', '/'), HOST.replace('.', '/')));
		RemoldAgent.loadedClassesMap.put(HOST, host);
		RemoldAgent.loadedClassesMap.put(ANON, anon);

		ScriptedInstrumentation inst = new ScriptedInstrumentation(defs -> false);
		RemoldAgent.swapInstrumentationForTest(inst.proxy);

		byte[] oldAnonBytes = classBytes(ANON.replace('.', '/'), HOST.replace('.', '/'));
		byte[] newAnonBytes = classBytes(ANON.replace('.', '/'), HOST.replace('.', '/'));
		byte[] cacheMarkerBytes = classBytes(NEW_ANON.replace('.', '/'), "java/lang/Object");

		RemoldAgent.AlignmentTransaction tx = new RemoldAgent.AlignmentTransaction(HOST);
		tx.targetClasses.add(ANON);
		tx.cacheUpdates.put(NEW_ANON, cacheMarkerBytes);

		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyTwoPhase(
			List.of(new ClassDefinition(anon, newAnonBytes)),
			Map.of(ANON, oldAnonBytes),
			List.of(ANON),
			List.of(tx),
			skips,
			Set.of());

		assertTrue(outcome.successful().contains(ANON), "stage C must succeed for changed anon");
		assertTrue(outcome.rolledBack().isEmpty(), "no rollback expected: " + outcome.rolledBack());
		assertTrue(tx.committed, "unchanged-host transaction must remain active and commit after stage C");
		assertArrayEquals(cacheMarkerBytes, RemoldAgent.bytecodeCache.get(NEW_ANON),
			"transaction cacheUpdates must be written on commit");
	}

	@Test
	void applyTwoPhaseRollsBackUnchangedHostTransactionWhenStageCFails() {
		FixtureLoader loader = new FixtureLoader(TwoPhaseCoordinatorEdgeCaseTest.class.getClassLoader());
		Class<?> host = loader.define(HOST, classBytes(HOST.replace('.', '/'), "java/lang/Object"));
		Class<?> anon = loader.define(ANON, classBytes(ANON.replace('.', '/'), HOST.replace('.', '/')));
		RemoldAgent.loadedClassesMap.put(HOST, host);
		RemoldAgent.loadedClassesMap.put(ANON, anon);

		ScriptedInstrumentation inst = new ScriptedInstrumentation(defs -> false);
		RemoldAgent.swapInstrumentationForTest(inst.proxy);
		TwoPhaseCoordinator.STAGE_C_OPERATION = defs -> {
			throw new UnsupportedOperationException("injected stage C failure");
		};

		byte[] oldAnonBytes = classBytes(ANON.replace('.', '/'), HOST.replace('.', '/'));
		byte[] newAnonBytes = classBytes(ANON.replace('.', '/'), HOST.replace('.', '/'));
		byte[] pendingNewBytes = classBytes(NEW_ANON.replace('.', '/'), "java/lang/Object");

		RemoldAgent.AlignmentTransaction tx = new RemoldAgent.AlignmentTransaction(HOST);
		tx.targetClasses.add(ANON);
		tx.pendingAdds.put(NEW_ANON, pendingNewBytes);
		tx.pinOldBytes.put(ANON, oldAnonBytes);

		RemoldAgent.RoundSkips skips = new RemoldAgent.RoundSkips();
		RemoldAgent.RedefineOutcome outcome = TwoPhaseCoordinator.applyTwoPhase(
			List.of(new ClassDefinition(anon, newAnonBytes)),
			Map.of(ANON, oldAnonBytes),
			List.of(ANON),
			List.of(tx),
			skips,
			Set.of());

		assertFalse(tx.committed, "transaction must not commit when stage C fails");
		assertTrue(outcome.rolledBack().contains(HOST) && outcome.rolledBack().contains(ANON),
			"failed stage C must roll back unchanged-host transaction group: " + outcome.rolledBack());
		assertFalse(AnnotationTransformer.pendingAlignedClasses.containsKey(NEW_ANON),
			"preRegistered pendingAdds must not leak when stage C fails");
		assertArrayEquals(oldAnonBytes, AnnotationTransformer.pendingAlignedClasses.get(ANON),
			"old bytes must be pinned when stage C fails");
	}

	private static byte[] classBytes(String internalName, String superName) {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, superName, null);
		MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}

	private static final class FixtureLoader extends ClassLoader {
		FixtureLoader(ClassLoader parent) {
			super(parent);
		}

		Class<?> define(String dotName, byte[] bytes) {
			return defineClass(dotName, bytes, 0, bytes.length);
		}
	}

	private static final class ScriptedInstrumentation implements InvocationHandler {
		private final Predicate<ClassDefinition[]> shouldFail;
		final Instrumentation proxy = (Instrumentation) Proxy.newProxyInstance(
			TwoPhaseCoordinatorEdgeCaseTest.class.getClassLoader(), new Class<?>[] {Instrumentation.class}, this);

		ScriptedInstrumentation(Predicate<ClassDefinition[]> shouldFail) {
			this.shouldFail = shouldFail;
		}

		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			return switch (method.getName()) {
				case "isRedefineClassesSupported", "isRetransformClassesSupported",
				     "isModifiableClass", "isRetransformClassesSupportedByDefault" -> true;
				case "getAllLoadedClasses", "getInitiatedClasses" -> new Class<?>[0];
				case "redefineClasses" -> {
					ClassDefinition[] defs = (ClassDefinition[]) args[0];
					if (this.shouldFail.test(defs)) {
						throw new UnsupportedOperationException("scripted redefine failure");
					}
					yield null;
				}
				case "addTransformer", "removeTransformer" -> true;
				case "getObjectSize" -> 0L;
				default -> defaultFor(method.getReturnType());
			};
		}

		private static Object defaultFor(Class<?> type) {
			if (!type.isPrimitive()) return null;
			if (type == boolean.class) return false;
			if (type == long.class) return 0L;
			return 0;
		}
	}
}
