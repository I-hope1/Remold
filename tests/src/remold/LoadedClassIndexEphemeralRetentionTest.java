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
import remold.vcs.AlignmentMetaStore;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C3 regression lock: the loaded-class index must never strongly retain the throwaway copies that
 * {@link LayoutPredictor.EphemeralClassLoader} defines while predicting a new layout.
 *
 * <p>Why it matters ({@code docs/status.md} §5 risk 13/15): the snapshot is rebuilt every round from
 * {@code Instrumentation.getAllLoadedClasses()}, which also lists prediction copies that are already
 * garbage but not yet collected. Registering them pins the copy, and the copy pins its throwaway
 * loader, so neither can ever be collected - the next round's snapshot then sees and re-registers
 * them. That is the linear retention measured by the soak carrier (100 rounds ⇒ 10 live copies plus
 * 10 live throwaway loaders, Metaspace +4.45 MB over 1000 rounds); a plain
 * {@code Instrumentation.redefineClasses} ablation keeps zero.</p>
 *
 * <p>Control (anti-vacuous): the same index must still pin a <b>live</b> class of the same name - the
 * assertions below stay red if the index is "fixed" by simply dropping everything.</p>
 */
class LoadedClassIndexEphemeralRetentionTest {

	private static final String INTERNAL = "probe/retain/Predicted";
	private static final String DOT = "probe.retain.Predicted";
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

	// ------------------------------------------------------------------ unit level

	@Test
	@DisplayName("a throwaway prediction copy is not registered and stays collectable")
	void throwawayCopyIsNeverRegisteredAndStaysCollectable() {
		LoadedClassIndex index = new LoadedClassIndex();
		WeakReference<?>[] refs = registerThrowaway(index);

		assertEquals(0, index.copyCount(DOT), "a throwaway copy must not enter the index at all");
		assertNull(index.get(DOT), "the name-only lookup must not hand out a prediction copy");
		assertTrue(index.isEmpty(), "the index must stay empty when only a throwaway copy was offered");
		assertTrue(index.values().stream().noneMatch(c -> LayoutPredictor.isEphemeralLoader(c.getClassLoader())),
			"no value of the index may be a throwaway prediction copy");

		assertCollected(refs, "the throwaway copy and its loader after the index refused it");
	}

	@Test
	@DisplayName("a live copy of the same name keeps governing, the throwaway one is dropped")
	void liveCopyKeepsGoverningWhenAThrowawayCopyAppears() throws Exception {
		FixtureLoader liveLoader = new FixtureLoader();
		Class<?> live = liveLoader.define(DOT, BYTES);
		long liveScope = AlignmentMetaStore.INSTANCE.loaderScopeId(liveLoader);

		LoadedClassIndex index = new LoadedClassIndex();
		index.put(liveScope, DOT, live);
		WeakReference<?>[] refs = registerThrowaway(index);

		assertEquals(1, index.copyCount(DOT), "only the live copy may be stored");
		assertSame(live, index.get(DOT), "the live class stays the authoritative copy");
		assertSame(live, index.get(liveScope, DOT), "the exact scope lookup is unchanged");
		assertCollected(refs, "the throwaway copy offered next to a live copy");
	}

	@Test
	@DisplayName("the production snapshot builder drops throwaway copies but keeps the live class")
	void snapshotBuilderDropsThrowawayCopies() throws Exception {
		FixtureLoader liveLoader = new FixtureLoader();
		Class<?> live = liveLoader.define(DOT, BYTES);
		WeakReference<?>[] refs = snapshotWithThrowaway(live);

		LoadedClassIndex snapshot = RemoldAgent.loadedClassIndex();
		assertEquals(1, snapshot.copyCount(DOT), "the snapshot must keep exactly the live copy");
		assertSame(live, snapshot.get(DOT), "the snapshot's name-only lookup must resolve the live class");
		assertCollected(refs, "the throwaway copy offered to loadClassSnap");
	}

	// ------------------------------------------------------------------ soak shape

	@Test
	@DisplayName("N snapshot rebuilds do not keep N throwaway loaders alive (soak --strict shape)")
	void repeatedSnapshotRebuildsDoNotAccumulateThrowawayLoaders() throws Exception {
		FixtureLoader liveLoader = new FixtureLoader();
		Class<?> live = liveLoader.define(DOT, BYTES);

		// One installed snapshot rebuilt ten times; every rebuild is offered the live class plus every
		// still-reachable throwaway copy - exactly what getAllLoadedClasses() reports while the
		// garbage from earlier rounds has not been collected yet.
		List<WeakReference<ClassLoader>> loaders = rebuildSnapshots(live, 10);

		LoadedClassIndex installed = RemoldAgent.loadedClassIndex();
		assertEquals(1, installed.copyCount(DOT),
			"ten snapshot rebuilds must not accumulate throwaway copies (actual coples: "
				+ installed.copyCount(DOT) + ")");
		assertEquals(0, aliveCount(loaders),
			"no throwaway loader may survive the snapshot rebuilds (actual alive: " + aliveCount(loaders) + ")");
		assertSame(live, installed.get(DOT), "the live copy must still be the one the index resolves");
	}

	// ------------------------------------------------------------------ fixtures

	private static WeakReference<?>[] registerThrowaway(LoadedClassIndex index) {
		LayoutPredictor.EphemeralClassLoader loader = newThrowawayLoader();
		Class<?> copy;
		try {
			copy = loader.loadClass(DOT);
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException(e);
		}
		assertTrue(LayoutPredictor.isEphemeralLoader(copy.getClassLoader()),
			"precondition: the fixture copy must really come from a throwaway loader");
		index.put(AlignmentMetaStore.INSTANCE.loaderScopeId(loader), DOT, copy);
		return new WeakReference<?>[] {new WeakReference<>(loader), new WeakReference<>(copy)};
	}

	private static WeakReference<?>[] snapshotWithThrowaway(Class<?> live) {
		LayoutPredictor.EphemeralClassLoader loader = newThrowawayLoader();
		Class<?> copy;
		try {
			copy = loader.loadClass(DOT);
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException(e);
		}
		RemoldAgent.loadClassSnap(new Class<?>[] {live, copy});
		return new WeakReference<?>[] {new WeakReference<>(loader), new WeakReference<>(copy)};
	}

	private static List<WeakReference<ClassLoader>> rebuildSnapshots(Class<?> live, int rounds) {
		List<WeakReference<ClassLoader>> loaders = new ArrayList<>();
		List<WeakReference<Class<?>>> copies = new ArrayList<>();
		for (int round = 0; round < rounds; round++) {
			LayoutPredictor.EphemeralClassLoader loader = newThrowawayLoader();
			Class<?> copy;
			try {
				copy = loader.loadClass(DOT);
			} catch (ClassNotFoundException e) {
				throw new IllegalStateException(e);
			}
			loaders.add(new WeakReference<>(loader));
			copies.add(new WeakReference<>(copy));

			List<Class<?>> visible = new ArrayList<>();
			visible.add(live);
			for (WeakReference<Class<?>> ref : copies) {
				Class<?> stillLoaded = ref.get();
				if (stillLoaded != null) {
					visible.add(stillLoaded);
				}
			}
			RemoldAgent.loadClassSnap(visible.toArray(new Class<?>[0]));
		}
		return loaders;
	}

	private static LayoutPredictor.EphemeralClassLoader newThrowawayLoader() {
		return new LayoutPredictor.EphemeralClassLoader(Map.of(INTERNAL, BYTES), null,
			LoadedClassIndexEphemeralRetentionTest.class.getClassLoader());
	}

	/** Explicit full GC with a bounded retry loop: class unloading needs the reference to be dead, not just weak. */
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
			sleep(50L);
		}
		List<String> alive = new ArrayList<>();
		for (WeakReference<?> ref : refs) {
			if (ref != null && ref.get() != null) {
				alive.add(String.valueOf(ref.get()));
			}
		}
		fail("still strongly reachable after full GC, so something pins it: " + what + " -> " + alive);
	}

	private static int aliveCount(List<WeakReference<ClassLoader>> refs) {
		long deadline = System.nanoTime() + 5_000_000_000L;
		int alive = refs.size();
		while (System.nanoTime() < deadline) {
			System.gc();
			alive = 0;
			for (WeakReference<ClassLoader> ref : refs) {
				if (ref.get() != null) {
					alive++;
				}
			}
			if (alive == 0) {
				return 0;
			}
			sleep(50L);
		}
		return alive;
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Three instance fields so the fixture is a plausible layout-prediction target. */
	private static byte[] classBytes() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, INTERNAL, null, "java/lang/Object", null);
		for (String field : new String[] {"a", "b", "c"}) {
			FieldVisitor fv = cw.visitField(Opcodes.ACC_PUBLIC, field, "I", null, null);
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
			super("retain-fixture", LoadedClassIndexEphemeralRetentionTest.class.getClassLoader());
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
