package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

import java.io.InputStream;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import remold.ClassDiffUtil;
import remold.ClassDiffUtil.ClassDiff;
import remold.RemoldAgent;
import remold.util.Names;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A class registered in the same-batch view whose new bytes are byte-identical to its runtime
 * baseline is a no-op redefine: its constructor chain cannot have changed, so value replay must not
 * fail closed with {@code VALUE-REPLAY-CONSTRUCTED-CHANGED}. Genuinely changed classes (and
 * apply-targets) keep the fail-closed behaviour.
 */
class ValueReplayBatchCandidateTest {

	private static final Class<?> HOST = ValueReplayBatchCandidateTest.class;
	private static final String INTERNAL = Names.internal(HOST.getName());

	@BeforeEach
	void enableInitFix() {
		RemoldAgent.INIT_FIX = true;
	}

	@AfterEach
	void clearBatchState() {
		InitFix.endBatchBytecodeView();
	}

	@Test
	void byteIdenticalNoOpIsNotAValueReplayCandidate() throws Exception {
		byte[] same = classBytes();
		ClassDiff noChange = ClassDiffUtil.diff(same, same);
		assertFalse(noChange.hasChange(), "premise: the two byte arrays are identical");

		withBatch(same, noChange, () ->
			assertFalse(InitFix.valueReplayBatchCandidate(HOST.getClassLoader(), INTERNAL, Set.of()),
				"an unchanged no-op redefine must not poison the value-replay constructor probe"));
	}

	@Test
	void genuinelyChangedClassIsStillAValueReplayCandidate() throws Exception {
		byte[] original = classBytes();
		byte[] changed = addMarkerField(original);
		ClassDiff change = ClassDiffUtil.diff(original, changed);
		assertTrue(change.hasChange(), "premise: the modified class differs");

		withBatch(changed, change, () ->
			assertTrue(InitFix.valueReplayBatchCandidate(HOST.getClassLoader(), INTERNAL, Set.of()),
				"a genuinely changed constructed type must stay fail-closed"));
	}

	@Test
	void applyTargetStaysACandidateEvenWhenTheClassIsUnchanged() throws Exception {
		byte[] same = classBytes();
		ClassDiff noChange = ClassDiffUtil.diff(same, same);

		withBatch(same, noChange, () ->
			assertTrue(InitFix.valueReplayBatchCandidate(
					HOST.getClassLoader(), INTERNAL, Set.of(INTERNAL)),
				"an A-tier apply target keeps the fail-closed A2 verdict"));
	}

	private static void withBatch(byte[] bytes, ClassDiff diff, ThrowingRunnable body) throws Exception {
		Map<String, byte[]> byName = new LinkedHashMap<>();
		byName.put(HOST.getName(), bytes);
		Map<ClassLoader, Map<String, byte[]>> view = new IdentityHashMap<>();
		view.put(HOST.getClassLoader(), byName);
		InitFix.beginBatchBytecodeView(view);
		try {
			InitFix.transform(HOST, bytes, diff);
			body.run();
		} finally {
			InitFix.endBatchBytecodeView();
		}
	}

	private static byte[] classBytes() throws Exception {
		try (InputStream in = HOST.getClassLoader().getResourceAsStream(INTERNAL + ".class")) {
			if (in == null) throw new IllegalStateException("cannot read class bytes for " + INTERNAL);
			return in.readAllBytes();
		}
	}

	private static byte[] addMarkerField(byte[] original) {
		ClassNode node = new ClassNode();
		new ClassReader(original).accept(node, 0);
		node.fields.add(new FieldNode(
			Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "marker$changed", "I", null, null));
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return writer.toByteArray();
	}

	@FunctionalInterface
	private interface ThrowingRunnable {
		void run() throws Exception;
	}
}
