package remold;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.instrument.ClassDefinition;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import remold.annotation.OnReload;

/**
 * Two reload rounds whose {@code @OnReload} tasks are still queued when the second round starts.
 *
 * <p>{@link BatchHotswapExecutor#processAnnotations} clears the round-scoped dedup state on the
 * <b>dispatching</b> thread and then queues the per-class work with {@code postToMain}. When the
 * dispatcher is asynchronous — the Arc plugin installs {@code arc.Core.app.post}, so the task runs on a
 * later frame — the clear and the guarded execution are in different rounds. The second clear wipes the
 * first round's keys before the first round's task has run, and then the first round's execution
 * inserts a key that suppresses the second round's callback for the same class.
 *
 * <p>This test is a reproduction, not a guarantee of current behaviour: it fails on the current code.
 */
class OnReloadQueuedDispatchRoundTest {

	private static final String INTERNAL = "test/QueuedRoundHost";
	private static final String DOT = "test.QueuedRoundHost";

	@AfterEach
	void restore() {
		RemoldAgent.setMainThreadDispatcher(null);
	}

	@Test
	void queuedRoundsDoNotSuppressEachOther() throws Exception {
		byte[] bytes = buildHost();
		Class<?> host = defineAndInit(DOT, bytes);

		List<Runnable> queue = new ArrayList<>();
		RemoldAgent.setMainThreadDispatcher(queue::add);

		// round 1 and round 2 both happen before the main thread drains anything
		RemoldAgent.processAnnotations(List.of(new ClassDefinition(host, bytes)));
		RemoldAgent.processAnnotations(List.of(new ClassDefinition(host, bytes)));
		assertEquals(2, queue.size(), "each round must queue one per-class task");

		for (Runnable task : queue) task.run();

		assertEquals(2, host.getField("hits").getInt(null),
			"@OnReload must run once per reload round; a queued round must not be deduped against"
				+ " another round's execution");
	}

	/**
	 * The external-redefine path ({@code scheduleDeferredPostRedefine}) calls the single-class entry. It used
	 * to inherit whatever keys the last batch left behind, so a class reloaded by the IDE right after a batch
	 * never got its callback. With per-round state it must run again.
	 */
	@Test
	void externalRedefineAfterABatchStillRunsTheCallback() throws Exception {
		byte[] bytes = buildHost();
		Class<?> host = defineAndInit(DOT, bytes);

		List<Runnable> queue = new ArrayList<>();
		RemoldAgent.setMainThreadDispatcher(queue::add);

		RemoldAgent.processAnnotations(List.of(new ClassDefinition(host, bytes)));
		assertEquals(1, queue.size());
		queue.get(0).run();
		assertEquals(1, host.getField("hits").getInt(null), "the batch round must run the callback once");

		// same class, next round, single-class entry (what the external redefine path uses)
		RemoldAgent.processAnnotationsInternal(host);
		assertEquals(2, host.getField("hits").getInt(null),
			"a later single-class round must not be deduped against the previous batch's keys");
	}

	@Test
	void inheritedStaticOnReloadRunsOnceWhenParentAndChildRedefinedInSameRound() throws Exception {
		String parentInternal = "test/InheritedStaticReloadParent";
		String parentDot = "test.InheritedStaticReloadParent";
		String childInternal = "test/InheritedStaticReloadChild";
		String childDot = "test.InheritedStaticReloadChild";
		byte[] parentBytes = buildStaticReloadClass(parentInternal, "java/lang/Object", true);
		byte[] childBytes = buildStaticReloadClass(childInternal, parentInternal, false);

		ClassLoader cl = new ClassLoader(OnReloadQueuedDispatchRoundTest.class.getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if (parentDot.equals(name)) return defineClass(name, parentBytes, 0, parentBytes.length);
				if (childDot.equals(name)) return defineClass(name, childBytes, 0, childBytes.length);
				return super.findClass(name);
			}
		};
		Class<?> parent = Class.forName(parentDot, true, cl);
		Class<?> child = Class.forName(childDot, true, cl);

		List<Runnable> queue = new ArrayList<>();
		RemoldAgent.setMainThreadDispatcher(queue::add);

		RemoldAgent.processAnnotations(List.of(
			new ClassDefinition(parent, parentBytes),
			new ClassDefinition(child, childBytes)));
		for (Runnable task : queue) task.run();

		assertEquals(1, parent.getField("hits").getInt(null),
			"inherited static @OnReload must execute once per round even when both parent and child are redefined");
	}

	private static byte[] buildHost() {
		return buildStaticReloadClass(INTERNAL, "java/lang/Object", true);
	}

	private static byte[] buildStaticReloadClass(String internalName, String superInternal, boolean withOnReload) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, superInternal, null);
		if (withOnReload) {
			cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "hits", "I", null, 0).visitEnd();
			MethodVisitor onReload =
				cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "onReload", "()V", null, null);
			onReload.visitAnnotation(Type.getDescriptor(OnReload.class), true).visitEnd();
			onReload.visitCode();
			onReload.visitFieldInsn(Opcodes.GETSTATIC, internalName, "hits", "I");
			onReload.visitInsn(Opcodes.ICONST_1);
			onReload.visitInsn(Opcodes.IADD);
			onReload.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "hits", "I");
			onReload.visitInsn(Opcodes.RETURN);
			onReload.visitMaxs(2, 0);
			onReload.visitEnd();
		}
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static Class<?> defineAndInit(String dotName, byte[] bytes) throws Exception {
		ClassLoader cl = new ClassLoader(OnReloadQueuedDispatchRoundTest.class.getClassLoader()) {
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException {
				if (dotName.equals(name)) return defineClass(name, bytes, 0, bytes.length);
				return super.findClass(name);
			}
		};
		return Class.forName(dotName, true, cl);
	}
}
