package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Instruction-stream gate: bytes about to be handed to {@code redefineClasses} must decode as a legal JVMS
 * instruction stream.
 *
 * <p>Regression driver: corpus entry {@code B01-illegal-opcode} (opcode {@code 0xCB} inside {@code value()I}) passes
 * magic / constant pool / major / name / ASM structure (ASM skips method bodies when the visitor returns no
 * {@code MethodVisitor}) and used to reach the JVM. Stock JVMs answer {@code VerifyError}; JBR + enhanced redefinition
 * <b>applies it</b> and the first call kills the process ({@code SIGSEGV}, measured on 21.0.8 / 25.0.4.1).</p>
 */
public class BytecodeCodeCheckTest {

	private static final String CORPUS = "adversarial/reject/corpus/payloads/";
	private static final String CODE = "Code";

	/** The measured defect: a reserved opcode must never be classified as "safe to redefine". */
	@Test
	void illegalOpcodePayloadIsRejected() throws IOException {
		byte[] bytes = corpus("B01-illegal-opcode.class");

		String problem = BytecodeCodeCheck.problem(bytes);
		assertNotNull(problem, "opcode 0xCB must be refused before redefineClasses");
		assertTrue(problem.contains("reserved opcode"),
			"the refusal must name the opcode class (reserved/illegal): " + problem);
	}

	/** Negative control: the same class shape with legal instructions must pass (the gate cannot be a blanket block). */
	@Test
	void legalInstructionStreamsAreAccepted() {
		assertNull(BytecodeCodeCheck.problem(validClass()), "a well-formed class must pass the instruction gate");

		assertNull(BytecodeCodeCheck.problem(switchClass()),
			"tableswitch/lookupswitch padding and target tables must decode (a decoder bug would reject real code)");

		assertNull(BytecodeCodeCheck.problem(wideClass()),
			"wide-prefixed local access must decode");
	}

	/** Mutating one instruction byte into a reserved opcode must flip the verdict for an otherwise-valid class. */
	@Test
	void reservedOpcodeInjectedIntoValidClassIsRejected() {
		byte[] original = validClass();
		byte[] mutated = original.clone();
		int at = firstInstructionOffset(mutated);
		mutated[at] = (byte) 0xCB;

		assertNull(BytecodeCodeCheck.problem(original), "precondition: the unmutated class passes");
		String problem = BytecodeCodeCheck.problem(mutated);
		assertNotNull(problem, "a reserved opcode planted in a legal class must be refused");
		assertTrue(problem.contains("reserved opcode"), "refusal must name the reason: " + problem);
	}

	/** The structural gate keeps its own reasons; the instruction gate must not swallow them. */
	@Test
	void truncatedPayloadKeepsItsStructuralReason() throws IOException {
		byte[] bytes = corpus("G01-truncated-one-byte.class");

		assertNotNull(BytecodeCodeCheck.problem(bytes),
			"a one-byte payload cannot decode; the instruction gate must stay fail-closed");
	}

	// ---------------------------------------------------------------- fixtures

	/** {@code probe/CodeTarget} with a plain arithmetic body and a branch — no exotic encodings. */
	static byte[] validClass() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/CodeTarget", null, "java/lang/Object", null);
		MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		init.visitCode();
		init.visitVarInsn(Opcodes.ALOAD, 0);
		init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		init.visitInsn(Opcodes.RETURN);
		init.visitMaxs(1, 1);
		init.visitEnd();

		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "value", "(I)I", null, null);
		body.visitCode();
		Label elseLabel = new Label();
		body.visitVarInsn(Opcodes.ILOAD, 1);
		body.visitJumpInsn(Opcodes.IFEQ, elseLabel);
		body.visitVarInsn(Opcodes.ILOAD, 1);
		body.visitInsn(Opcodes.ICONST_1);
		body.visitInsn(Opcodes.IADD);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(elseLabel);
		body.visitInsn(Opcodes.ICONST_0);
		body.visitInsn(Opcodes.IRETURN);
		body.visitMaxs(2, 2);
		body.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** Both switch forms, including the padding path (non-multiple-of-4 instruction offsets). */
	static byte[] switchClass() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/SwitchTarget", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "pick", "(I)I", null, null);
		body.visitCode();
		body.visitVarInsn(Opcodes.ILOAD, 1);
		Label tableDefault = new Label();
		Label tableOne = new Label();
		Label tableTwo = new Label();
		body.visitTableSwitchInsn(1, 2, tableDefault, tableOne, tableTwo);
		body.visitLabel(tableOne);
		body.visitInsn(Opcodes.ICONST_1);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(tableTwo);
		body.visitInsn(Opcodes.ICONST_2);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(tableDefault);
		body.visitVarInsn(Opcodes.ILOAD, 1);
		Label lookupDefault = new Label();
		Label lookupFive = new Label();
		body.visitLookupSwitchInsn(lookupDefault, new int[]{5}, new Label[]{lookupFive});
		body.visitLabel(lookupFive);
		body.visitInsn(Opcodes.ICONST_5);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(lookupDefault);
		body.visitInsn(Opcodes.ICONST_M1);
		body.visitInsn(Opcodes.IRETURN);
		body.visitMaxs(2, 2);
		body.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/** {@code wide iinc} on a local index above 255 (the {@code wide} prefix path). */
	static byte[] wideClass() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/WideTarget", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "bump", "()I", null, null);
		body.visitCode();
		body.visitIincInsn(300, 1);
		body.visitVarInsn(Opcodes.ILOAD, 300);
		body.visitInsn(Opcodes.IRETURN);
		body.visitMaxs(1, 301);
		body.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	/**
	 * First instruction byte of the fixture's {@code <init>} body. The fixture is emitted by {@link ClassWriter}, so
	 * the constructor's instruction stream starts with {@code aload_0} right after the {@code Code} attribute header;
	 * scanning for the first {@code 0x2A} after the {@code Code} Utf8 text is enough for this self-contained fixture.
	 */
	private static int firstInstructionOffset(byte[] bytes) {
		byte[] name = CODE.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		for (int i = 0; i < bytes.length - name.length; i++) {
			boolean match = true;
			for (int j = 0; j < name.length; j++) {
				if (bytes[i + j] != name[j]) { match = false; break; }
			}
			if (!match) continue;
			for (int k = i + name.length; k < bytes.length; k++) {
				if ((bytes[k] & 0xFF) == 0x2A) return k;
			}
		}
		throw new IllegalStateException("cannot locate the first instruction in the fixture");
	}

	private static byte[] corpus(String name) throws IOException {
		Path[] candidates = {
			Path.of("adversarial", "reject", "corpus", "payloads", name),
			Path.of("tests", CORPUS + name),
		};
		for (Path candidate : candidates) {
			if (Files.isRegularFile(candidate)) return Files.readAllBytes(candidate);
		}
		throw new IllegalStateException("cannot locate corpus payload " + name
			+ " (looked in " + List.of(candidates) + ")");
	}
}
