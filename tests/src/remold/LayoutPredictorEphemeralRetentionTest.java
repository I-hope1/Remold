package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import remold.offset.LayoutPredictor;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Layout prediction must stay a pure read: it defines throwaway copies in a disposable loader and
 * must leave nothing reachable behind (invariant C3).
 *
 * <p>Contract kept intact: the prediction copy never arbitrates and never enters the agent's
 * loaded-class snapshot (risk 13/15 in {@code docs/status.md} §5), while the predicted offsets keep
 * matching the physical layout the VM will apply.</p>
 *
 * <p>Control (anti-vacuous): the same fixture class loaded by a normal loader must stay reachable and
 * must stay the authoritative copy, so "collect everything" cannot satisfy these assertions.</p>
 */
class LayoutPredictorEphemeralRetentionTest {

	private static final String INTERNAL = "probe/retain/PredictTarget";
	private static final String DOT = "probe.retain.PredictTarget";
	private static final byte[] BYTES = classBytes();

	private final RemoldAgent.Logger originalLogger = RemoldAgent.logger;
	private LoadedClassIndex originalIndex;

	@BeforeEach
	void install() {
		RemoldAgent.logger = new QuietLogger();
		this.originalIndex = RemoldAgent.loadedClassIndex();
	}

	@AfterEach
	void restore() {
		RemoldAgent.loadedClassesMap = this.originalIndex;
		RemoldAgent.logger = this.originalLogger;
	}

	@Test
	@DisplayName("predicted offsets still match the declared instance fields (the prediction keeps working)")
	void predictedOffsetsStayCorrect() {
		Map<String, Long> offsets = LayoutPredictor.predictOffsets(DOT, Map.of(INTERNAL, BYTES), null,
			LayoutPredictorEphemeralRetentionTest.class.getClassLoader());

		assertNotNull(offsets, "the prediction must succeed for a self-contained fixture class");
		assertEquals(List.of("a", "b", "c"), List.copyOf(offsets.keySet()),
			"the prediction must report every declared instance field exactly once");
		for (Map.Entry<String, Long> entry : offsets.entrySet()) {
			assertTrue(entry.getValue() > 0L, "offset of " + entry.getKey() + " must be a real instance offset");
		}
		assertEquals(3, offsets.values().stream().distinct().count(),
			"the three instance fields must own three distinct slots");
	}

	@Test
	@DisplayName("twenty prediction rounds leave nothing registered in the agent snapshot")
	void predictionRoundsLeaveNothingRegistered() {
		LoadedClassIndex before = RemoldAgent.loadedClassIndex();
		for (int round = 0; round < 20; round++) {
			assertNotNull(LayoutPredictor.predictOffsets(DOT, Map.of(INTERNAL, BYTES), null,
					LayoutPredictorEphemeralRetentionTest.class.getClassLoader()),
				"prediction round " + round + " must keep succeeding");
		}
		LoadedClassIndex after = RemoldAgent.loadedClassIndex();
		assertSame(before, after, "layout prediction must not swap the agent's loaded-class snapshot");
		assertEquals(0, after.copyCount(DOT), "no prediction copy may be registered in the snapshot");
	}

	@Test
	@DisplayName("the throwaway loader stays collectable while the live class governs arbitration")
	void throwawayLoaderStaysCollectable() throws Exception {
		FixtureLoader liveLoader = new FixtureLoader();
		Class<?> live = liveLoader.define(DOT, BYTES);
		WeakReference<?>[] refs = throwawayPair();

		boolean[] verdicts = arbitrationVerdicts(live, refs);
		assertFalse(verdicts[0], "a prediction copy must never displace the live class");
		assertTrue(verdicts[1], "the live class must displace a prediction copy (the ephemeral rule, not the rank)");
		assertTrue(verdicts[2], "arbitration must keep the live class, never the prediction copy");
		assertCollected(refs, "the throwaway loader after arbitration");
	}

	// ------------------------------------------------------------------ fixtures

	/** Creates the loader outside the caller's frame and returns weak refs plus the copy. */
	private static WeakReference<?>[] throwawayPair() throws ClassNotFoundException {
		LayoutPredictor.EphemeralClassLoader loader = new LayoutPredictor.EphemeralClassLoader(
			Map.of(INTERNAL, BYTES), null, LayoutPredictorEphemeralRetentionTest.class.getClassLoader());
		Class<?> copy = loader.loadClass(DOT);
		assertTrue(LayoutPredictor.isEphemeralLoader(loader), "precondition: the loader is a throwaway one");
		assertNotNull(copy, "precondition: the throwaway loader really defined a copy");
		return new WeakReference<?>[] {new WeakReference<>(loader), new WeakReference<>(copy)};
	}

	/** Arbitration verdicts in their own frame: no strong local may survive into the collection check. */
	private static boolean[] arbitrationVerdicts(Class<?> live, WeakReference<?>[] refs) {
		Class<?> copy = (Class<?>) refs[1].get();
		return new boolean[] {
			RemoldAgent.isBetterLoadedClassCandidate(copy, live),
			RemoldAgent.isBetterLoadedClassCandidate(live, copy),
			ClassCopySelector.prefer(live, copy) == live,
		};
	}

	private static void assertCollected(WeakReference<?>[] refs, String what) {
		long deadline = System.nanoTime() + 5_000_000_000L;
		while (System.nanoTime() < deadline) {
			System.gc();
			boolean gone = true;
			for (WeakReference<?> ref : refs) {
				if (ref != null && ref.get() != null) {
					gone = false;
				}
			}
			if (gone) {
				return;
			}
			try {
				Thread.sleep(50L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}
		fail("still strongly reachable after full GC: " + what);
	}

	private static byte[] classBytes() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
		Map<String, String> fields = new LinkedHashMap<>();
		for (String field : new String[] {"a", "b", "c"}) {
			fields.put(field, "I");
		}
		for (Map.Entry<String, String> field : fields.entrySet()) {
			FieldVisitor fv = cw.visitField(Opcodes.ACC_PUBLIC, field.getKey(), field.getValue(), null, null);
			fv.visitEnd();
		}
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static final class FixtureLoader extends ClassLoader {
		FixtureLoader() {
			super("predict-fixture", LayoutPredictorEphemeralRetentionTest.class.getClassLoader());
		}

		Class<?> define(String dotName, byte[] bytes) {
			return defineClass(dotName, bytes, 0, bytes.length);
		}
	}

	private static final class QuietLogger implements RemoldAgent.Logger {
		@Override public void log(String msg) { }
		@Override public void info(String msg) { }
		@Override public void warn(String msg) { }
		@Override public void error(String msg) { }
		@Override public void error(String msg, Throwable t) { }
	}
}
