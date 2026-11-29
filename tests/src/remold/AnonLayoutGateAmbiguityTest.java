package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tier 4 must compute structural candidate adjacency <b>before</b> applying the layout gate.
 *
 * <p>Scenario: the old {@code Host$1} is the worker (captures {@code val$seed}); the new version
 * prepends an unrelated anon ({@code Host$1}, no captures) and moves the worker to {@code Host$2}
 * (captures {@code val$seed} + {@code val$prepAnon}). Both new classes match the old one on the
 * Tier 4 shape. The layout gate rejects {@code (Host$2, Host$1)} because of the added synthetic
 * capture. Filtering that pair before counting bi-unique candidates used to shrink a 2-to-1
 * ambiguity into a fake 1-to-1 match, pairing the prepended anon with the survivor.</p>
 */
class AnonLayoutGateAmbiguityTest {

	private static final String HOST = "amb/Host";
	private static final String OLD_WORKER = HOST + "$1";
	private static final String NEW_PREP = HOST + "$1";
	private static final String NEW_WORKER = HOST + "$2";

	@Test
	void layoutGateMustNotTurnTwoToOneAmbiguityIntoAFakeBiUniquePair() {
		Map<String, byte[]> oldAnons = new LinkedHashMap<>();
		oldAnons.put(OLD_WORKER, anon(OLD_WORKER, new String[]{"val$seed"}, false));

		Map<String, byte[]> newAnons = new LinkedHashMap<>();
		newAnons.put(NEW_PREP, anon(NEW_PREP, new String[0], true));
		newAnons.put(NEW_WORKER, anon(NEW_WORKER, new String[]{"val$seed", "val$prepAnon"}, false));

		String previousGate = RemoldAgent.ANON_LAYOUT_GATE;
		RemoldAgent.ANON_LAYOUT_GATE = LayoutGate.MODE_REJECT;
		try {
			AnonClassAligner.Result res = AnonClassAligner.align(
				HOST, null, oldAnons, newAnons,
				name -> oldAnons.get(name.replace('.', '/')),
				name -> newAnons.get(name.replace('.', '/')),
				name -> true,
				new HashSet<>());

			assertTrue(res.orphanOldClasses.contains(OLD_WORKER),
				"the old worker must stay an orphan: " + res.orphanOldClasses);
			assertNotEquals(OLD_WORKER, res.renameMap.get(NEW_PREP),
				"the prepended anon must not steal the old worker identity: " + res.renameMap);
			assertFalse(OLD_WORKER.equals(res.renameMap.get(NEW_PREP)),
				"old worker became reachable through the prepended anon: " + res.renameMap);
		} finally {
			RemoldAgent.ANON_LAYOUT_GATE = previousGate;
		}
	}

	private static byte[] anon(String name, String[] captureFields, boolean prepBody) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER | Opcodes.ACC_SYNTHETIC,
			name, null, "java/lang/Object", new String[]{"java/lang/Runnable"});
		cw.visitNestHost(HOST);
		cw.visitOuterClass(HOST, "call", "()V");
		cw.visitInnerClass(name, null, null, Opcodes.ACC_FINAL | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC);
		for (String field : captureFields) {
			cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC,
				field, "I", null, null).visitEnd();
		}
		MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		ctor.visitCode();
		ctor.visitVarInsn(Opcodes.ALOAD, 0);
		ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		if (prepBody) {
			ctor.visitLdcInsn("prep-constructor");
			ctor.visitInsn(Opcodes.POP);
		}
		for (String field : captureFields) {
			ctor.visitVarInsn(Opcodes.ALOAD, 0);
			ctor.visitInsn(Opcodes.ICONST_0);
			ctor.visitFieldInsn(Opcodes.PUTFIELD, name, field, "I");
		}
		ctor.visitInsn(Opcodes.RETURN);
		ctor.visitMaxs(2, 1);
		ctor.visitEnd();

		MethodVisitor run = cw.visitMethod(Opcodes.ACC_PUBLIC, "run", "()V", null, null);
		run.visitCode();
		if (prepBody) {
			run.visitInsn(Opcodes.ICONST_5);
			run.visitInsn(Opcodes.ICONST_2);
			run.visitInsn(Opcodes.IMUL);
			run.visitInsn(Opcodes.POP);
		} else {
			run.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/System", "out", "Ljava/io/PrintStream;");
			run.visitLdcInsn("worker-body");
			run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/PrintStream", "println",
				"(Ljava/lang/String;)V", false);
		}
		run.visitInsn(Opcodes.RETURN);
		run.visitMaxs(2, 1);
		run.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
