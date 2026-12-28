package remold.ref;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import remold.ref.migration.CrossLoaderConflictGate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class InitFixSliceFusedBatchCrossLoaderTest {

	@Test
	void safeWriteFollowedByUnsafeWriteRefusesField() {
		MethodNode init = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null);
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
		// First write: safe constant
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new InsnNode(Opcodes.ICONST_1));
		init.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, "test/DummyHost", "x", "I"));
		// Second write: unsafe (unmapped constructor param)
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
		init.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, "test/DummyHost", "x", "I"));
		init.instructions.add(new InsnNode(Opcodes.RETURN));

		Map<String, String> reasons = new HashMap<>();
		Map<String, InitFix.FieldExtract> extracted = InitFixSliceExtractor.extractFieldInits(
		 null, "test/DummyHost", init, Set.of("x"), false, Set.of(),
		 Map.of(), Map.of(), true, null, reasons, null);

		assertFalse(extracted.containsKey("x"),
		 "Field with safe write followed by unsafe write must be refused rather than partially extracted");
		assertTrue(reasons.containsKey("x"), "Refusal reason should be recorded for field x");
	}

	@Test
	void unsafeWriteFollowedBySafeWriteRefusesField() {
		MethodNode init = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null);
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false));
		// First write: unsafe (unmapped constructor param)
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
		init.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, "test/DummyHost", "x", "I"));
		// Second write: safe constant
		init.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		init.instructions.add(new InsnNode(Opcodes.ICONST_2));
		init.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, "test/DummyHost", "x", "I"));
		init.instructions.add(new InsnNode(Opcodes.RETURN));

		Map<String, String> reasons = new HashMap<>();
		Map<String, InitFix.FieldExtract> extracted = InitFixSliceExtractor.extractFieldInits(
		 null, "test/DummyHost", init, Set.of("x"), false, Set.of(),
		 Map.of(), Map.of(), true, null, reasons, null);

		assertFalse(extracted.containsKey("x"),
		 "Field with unsafe write followed by safe write must be refused");
		assertTrue(reasons.containsKey("x"), "Refusal reason should be recorded for field x");
	}

	@Test
	void emitFusedBatchMethodSupportsMoreThan127SpecsWithoutBipushOverflow() {
		int count = 135;
		List<InitFixPatchEmitter.BatchSliceSpec> specs = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			List<AbstractInsnNode> body = List.of(
			 new VarInsnNode(Opcodes.ALOAD, 0),
			 new InsnNode(Opcodes.ICONST_1),
			 new FieldInsnNode(Opcodes.PUTFIELD, "test/BigHost", "f" + i, "I")
			);
			specs.add(new InitFixPatchEmitter.BatchSliceSpec("f" + i, body, 2, 0, -1, false));
		}

		MethodNode m = InitFixPatchEmitter.emitFusedBatchMethod("initBatchGroup$0", "test/BigHost", specs);

		Map<Integer, Integer> sipushCounts = new HashMap<>();
		for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof IntInsnNode ii) {
				if (ii.getOpcode() == Opcodes.BIPUSH) {
					assertTrue(ii.operand >= Byte.MIN_VALUE && ii.operand <= Byte.MAX_VALUE,
					 "BIPUSH operand out of signed byte range: " + ii.operand);
				} else if (ii.getOpcode() == Opcodes.SIPUSH) {
					sipushCounts.merge(ii.operand, 1, Integer::sum);
				}
			}
		}
		for (int j = 128; j < count; j++) {
			assertEquals(2, sipushCounts.getOrDefault(j, 0),
			 "Slot index " + j + " should be emitted via SIPUSH for both localActive[j] and localErrSlotOut[0]");
		}
	}

	@Test
	void crossLoaderConflictDetectedEvenWhenTargetClassAbsentFromSnapshot() {
		byte[] bytes = generateSimpleClass("remold/ref/CrossLoaderTestPeer");
		IsolatedLoader loaderA = new IsolatedLoader();
		IsolatedLoader loaderB = new IsolatedLoader();
		Class<?> classA = loaderA.define("remold.ref.CrossLoaderTestPeer", bytes);
		Class<?> classB = loaderB.define("remold.ref.CrossLoaderTestPeer", bytes);

		// Snapshot omits classA itself and contains only the conflicting peer in loaderB
		CrossLoaderConflictGate.Conflict conflict =
		 CrossLoaderConflictGate.findConflict(classA, new Class<?>[]{ classB });
		assertNotNull(conflict, "Cross-loader conflict must be detected even if targetClass is absent from snapshot");
		assertFalse(conflict.viaSubclass());
		assertEquals("remold.ref.CrossLoaderTestPeer", conflict.affectedClassName());

		// Snapshot containing only classA itself must not report a conflict
		assertNull(CrossLoaderConflictGate.findConflict(classA, new Class<?>[]{ classA }));
	}

	private static byte[] generateSimpleClass(String internalName) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static final class IsolatedLoader extends ClassLoader {
		IsolatedLoader() {
			super(null);
		}

		Class<?> define(String name, byte[] bytes) {
			return defineClass(name, bytes, 0, bytes.length);
		}
	}
}
