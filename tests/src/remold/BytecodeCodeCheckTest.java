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

	/**
	 * Regression: {@code lookupswitch} pairs are {@code (match: 4B, offset: 4B)} starting at {@code base + 8},
	 * so branch offsets live at {@code base + 12 + i * 8}. Reading {@code base + 8} instead treated the match key
	 * (e.g. sparse ints or {@code String.hashCode()} values) as a jump offset and falsely rejected valid classes.
	 */
	@Test
	void lookupSwitchWithLargeAndNegativeMatchKeysIsAccepted() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/SparseLookup", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "pick", "(I)I", null, null);
		body.visitCode();
		body.visitVarInsn(Opcodes.ILOAD, 1);
		Label def = new Label();
		Label neg = new Label();
		Label zero = new Label();
		Label big = new Label();
		Label max = new Label();
		body.visitLookupSwitchInsn(def, new int[]{-1_000_000, 0, 1_000_000, Integer.MAX_VALUE},
			new Label[]{neg, zero, big, max});
		body.visitLabel(neg);
		body.visitInsn(Opcodes.ICONST_1);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(zero);
		body.visitInsn(Opcodes.ICONST_2);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(big);
		body.visitInsn(Opcodes.ICONST_3);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(max);
		body.visitInsn(Opcodes.ICONST_4);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(def);
		body.visitInsn(Opcodes.ICONST_0);
		body.visitInsn(Opcodes.IRETURN);
		body.visitMaxs(1, 2);
		body.visitEnd();
		cw.visitEnd();

		assertNull(BytecodeCodeCheck.problem(cw.toByteArray()),
			"valid lookupswitch with sparse/negative match keys must pass");
	}

	/** Regression: corrupting the actual branch offset (base+12) of a lookupswitch must be rejected even if match=5 is small. */
	@Test
	void lookupSwitchWithOutOfRangeTargetOffsetIsRejected() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/CorruptLookup", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "pick", "(I)I", null, null);
		body.visitCode();
		body.visitVarInsn(Opcodes.ILOAD, 1); // pc=0 (iload_1, 1 byte)
		Label def = new Label();
		Label five = new Label();
		// pc=1: opcode 0xAB, pad=2 (pc+1=2 -> base=4), default@4, npairs@8, match@12 (=5), offset@16
		body.visitLookupSwitchInsn(def, new int[]{5}, new Label[]{five});
		body.visitLabel(five);
		body.visitInsn(Opcodes.ICONST_5);
		body.visitInsn(Opcodes.IRETURN);
		body.visitLabel(def);
		body.visitInsn(Opcodes.ICONST_0);
		body.visitInsn(Opcodes.IRETURN);
		body.visitMaxs(1, 2);
		body.visitEnd();
		cw.visitEnd();

		byte[] bytes = cw.toByteArray();
		assertNull(BytecodeCodeCheck.problem(bytes), "precondition: unmutated lookupswitch passes");

		int codeStart = firstCodeStart(bytes);
		assertTrue((bytes[codeStart + 1] & 0xFF) == 0xAB, "precondition: lookupswitch at pc=1");
		// base=4, match@12, offset@16 -> write 0x00010000 (65536) as target offset
		bytes[codeStart + 16] = 0x00;
		bytes[codeStart + 17] = 0x01;
		bytes[codeStart + 18] = 0x00;
		bytes[codeStart + 19] = 0x00;

		String problem = BytecodeCodeCheck.problem(bytes);
		assertNotNull(problem, "corrupted lookupswitch branch offset must be refused");
		assertTrue(problem.contains("switch target"), "refusal must name switch target: " + problem);
	}

	/** Regression: a truncated {@code wide} instruction at the end of {@code code_length} must fail before reading past code. */
	@Test
	void truncatedWideInstructionAtEndOfCodeIsRejected() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/TruncWide", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "f", "()V", null, null);
		body.visitCode();
		body.visitInsn(Opcodes.NOP);
		body.visitInsn(Opcodes.RETURN); // 2-byte code_length
		body.visitMaxs(0, 1);
		body.visitEnd();
		cw.visitEnd();

		byte[] bytes = cw.toByteArray();
		int codeStart = firstCodeStart(bytes);
		// Replace the 2-byte body with truncated `wide iload` (needs 4 bytes, only 2 bytes in code_length)
		bytes[codeStart] = (byte) 0xC4;
		bytes[codeStart + 1] = 0x15;

		String problem = BytecodeCodeCheck.problem(bytes);
		assertNotNull(problem, "truncated wide instruction must be refused");
		assertTrue(problem.contains("truncated wide"), "refusal must report truncated wide: " + problem);
	}

	/** Regression: 2-slot local instructions (lload/dload/lstore/dstore) require index + 1 < max_locals. */
	@Test
	void twoSlotLocalIndexAtMaxLocalsMinusOneIsRejected() {
		assertNotNull(
			BytecodeCodeCheck.problem(twoSlotLocalClass(Opcodes.LLOAD, 4, 5)),
			"lload 4 with max_locals=5 overflows slot 5 and must be refused");
		assertNull(
			BytecodeCodeCheck.problem(twoSlotLocalClass(Opcodes.LLOAD, 4, 6)),
			"lload 4 with max_locals=6 fits slots 4..5 and must pass");

		String wideProblem = BytecodeCodeCheck.problem(twoSlotLocalClass(Opcodes.DSTORE, 300, 301));
		assertNotNull(wideProblem, "wide dstore 300 with max_locals=301 overflows slot 301 and must be refused");
		assertTrue(wideProblem.contains("2-slot"), "refusal must indicate 2-slot local overflow: " + wideProblem);
		assertNull(
			BytecodeCodeCheck.problem(twoSlotLocalClass(Opcodes.DSTORE, 300, 302)),
			"wide dstore 300 with max_locals=302 fits slots 300..301 and must pass");
	}

	/** Regression: branch target landing inside a multi-byte instruction's operand must be rejected. */
	@Test
	void midInstructionBranchTargetIsRejected() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/MidBranch", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "f", "()I", null, null);
		body.visitCode();
		Label target = new Label();
		body.visitJumpInsn(Opcodes.GOTO, target); // pc=0..2
		body.visitLabel(target);                  // pc=3
		body.visitIntInsn(Opcodes.SIPUSH, 42);    // pc=3..5
		body.visitInsn(Opcodes.IRETURN);          // pc=6
		body.visitMaxs(1, 1);
		body.visitEnd();
		cw.visitEnd();

		byte[] bytes = cw.toByteArray();
		assertNull(BytecodeCodeCheck.problem(bytes), "precondition: valid branch passes");
		int codeStart = firstCodeStart(bytes);
		assertTrue((bytes[codeStart] & 0xFF) == 0xA7, "precondition: goto at pc=0");
		bytes[codeStart + 2] = 0x04; // jump to pc=4 (operand byte of sipush)

		String problem = BytecodeCodeCheck.problem(bytes);
		assertNotNull(problem, "branch into operand byte must be refused");
		assertTrue(problem.contains("branch target") && problem.contains("not an instruction boundary"),
			"refusal must report mid-instruction branch target: " + problem);
	}

	/** Regression: switch target landing inside a multi-byte instruction's operand must be rejected. */
	@Test
	void midInstructionSwitchTargetIsRejected() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/MidSwitch", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "pick", "(I)I", null, null);
		body.visitCode();
		body.visitVarInsn(Opcodes.ILOAD, 1); // pc=0
		Label def = new Label();
		Label five = new Label();
		body.visitLookupSwitchInsn(def, new int[]{5}, new Label[]{five}); // pc=1..19
		body.visitLabel(five);               // pc=20
		body.visitIntInsn(Opcodes.SIPUSH, 5); // pc=20..22
		body.visitInsn(Opcodes.IRETURN);     // pc=23
		body.visitLabel(def);                // pc=24
		body.visitInsn(Opcodes.ICONST_0);    // pc=25
		body.visitInsn(Opcodes.IRETURN);     // pc=26
		body.visitMaxs(1, 2);
		body.visitEnd();
		cw.visitEnd();

		byte[] bytes = cw.toByteArray();
		assertNull(BytecodeCodeCheck.problem(bytes), "precondition: valid lookupswitch passes");
		int codeStart = firstCodeStart(bytes);
		assertTrue((bytes[codeStart + 1] & 0xFF) == 0xAB, "precondition: lookupswitch at pc=1");
		// Shift the case offset by +1 so it lands on pc=21 (operand byte of sipush)
		bytes[codeStart + 19] = (byte) ((bytes[codeStart + 19] & 0xFF) + 1);

		String problem = BytecodeCodeCheck.problem(bytes);
		assertNotNull(problem, "switch target into operand byte must be refused");
		assertTrue(problem.contains("switch target") && problem.contains("not an instruction boundary"),
			"refusal must report mid-instruction switch target: " + problem);
	}

	/** Regression: exception table start_pc / handler_pc landing mid-instruction must be rejected. */
	@Test
	void midInstructionExceptionTableOffsetsAreRejected() {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/MidHandler", null, "java/lang/Object", null);
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "f", "()I", null, null);
		body.visitCode();
		Label tryStart = new Label();
		Label tryEnd = new Label();
		Label handler = new Label();
		body.visitTryCatchBlock(tryStart, tryEnd, handler, "java/lang/Throwable");
		body.visitLabel(tryStart);
		body.visitIntInsn(Opcodes.SIPUSH, 1); // pc=0..2
		body.visitLabel(tryEnd);
		body.visitInsn(Opcodes.IRETURN);      // pc=3
		body.visitLabel(handler);
		body.visitInsn(Opcodes.POP);          // pc=4
		body.visitIntInsn(Opcodes.SIPUSH, 2); // pc=5..7
		body.visitInsn(Opcodes.IRETURN);      // pc=8
		body.visitMaxs(1, 1);
		body.visitEnd();
		cw.visitEnd();

		byte[] bytes = cw.toByteArray();
		assertNull(BytecodeCodeCheck.problem(bytes), "precondition: valid exception table passes");
		int codeStart = firstCodeStart(bytes);
		int codeLength = ((bytes[codeStart - 4] & 0xFF) << 24) | ((bytes[codeStart - 3] & 0xFF) << 16)
		               | ((bytes[codeStart - 2] & 0xFF) << 8) | (bytes[codeStart - 1] & 0xFF);
		int et = codeStart + codeLength; // u2 count, u2 start_pc, u2 end_pc, u2 handler_pc

		byte[] badHandler = bytes.clone();
		badHandler[et + 7] = 6; // pc=6 is operand byte of sipush 2
		String handlerProblem = BytecodeCodeCheck.problem(badHandler);
		assertNotNull(handlerProblem, "exception handler_pc into operand byte must be refused");
		assertTrue(handlerProblem.contains("exception handler pc") && handlerProblem.contains("not an instruction boundary"),
			"refusal must report mid-instruction handler_pc: " + handlerProblem);

		byte[] badStart = bytes.clone();
		badStart[et + 3] = 1; // pc=1 is operand byte of sipush 1
		String startProblem = BytecodeCodeCheck.problem(badStart);
		assertNotNull(startProblem, "exception start_pc into operand byte must be refused");
		assertTrue(startProblem.contains("exception table start_pc") && startProblem.contains("not an instruction boundary"),
			"refusal must report mid-instruction start_pc: " + startProblem);
	}

	private static byte[] twoSlotLocalClass(int opcode, int localIndex, int maxLocals) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "probe/TwoSlotLocal", null, "java/lang/Object", null);
		boolean isLoad = (opcode == Opcodes.LLOAD || opcode == Opcodes.DLOAD);
		String desc = isLoad ? (opcode == Opcodes.LLOAD ? "()J" : "()D") : "()V";
		MethodVisitor body = cw.visitMethod(Opcodes.ACC_PUBLIC, "f", desc, null, null);
		body.visitCode();
		if (isLoad) {
			body.visitVarInsn(opcode, localIndex);
			body.visitInsn(opcode == Opcodes.LLOAD ? Opcodes.LRETURN : Opcodes.DRETURN);
		} else {
			body.visitInsn(opcode == Opcodes.LSTORE ? Opcodes.LCONST_0 : Opcodes.DCONST_0);
			body.visitVarInsn(opcode, localIndex);
			body.visitInsn(Opcodes.RETURN);
		}
		body.visitMaxs(2, maxLocals);
		body.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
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

	// ---------------------------------------------------------------- StackMapTable

	/** A well-formed table (two same_frame entries on instruction boundaries) must pass. */
	@Test
	void wellFormedStackMapTableIsAccepted() {
		byte[] code = {0x2A, (byte) 0xB7, 0x00, 0x01, (byte) 0xB1}; // aload_0, invokespecial, return
		byte[] attribute = {0x00, 0x02, 0x00, 0x02};                // 2 entries: offsets 0 and 3
		boolean[] starts = {true, false, false, true, false};

		assertNull(BytecodeCodeCheck.checkStackMapTable(attribute, 0, attribute.length, 0, code.length, starts,
		 new int[]{0, 1, 1}), "a structurally valid StackMapTable must pass");
	}

	/** Entry count that cannot be honest is rejected (the JBR-side "parses fine" shape). */
	@Test
	void stackMapEntryCountBeyondCodeLengthIsRejected() {
		byte[] attribute = {(byte) 0xFF, (byte) 0xFF, 0x07};         // 65535 entries for a 5-byte method
		String problem = BytecodeCodeCheck.checkStackMapTable(attribute, 0, attribute.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 1});

		assertNotNull(problem, "an implausible entry count must be refused");
		assertTrue(problem.contains("declares 65535 entries"), "the refusal must name the count: " + problem);
	}

	/** A frame that lands outside the method or mid-instruction is rejected. */
	@Test
	void stackMapFrameOffsetsMustBeInstructionBoundaries() {
		byte[] outside = {0x00, 0x01, 0x3F};                        // one same_frame at offset 63 in a 5-byte method
		assertNotNull(BytecodeCodeCheck.checkStackMapTable(outside, 0, outside.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 1}),
		 "a frame beyond code_length must be refused");

		byte[] midInstruction = {0x00, 0x01, 0x01};                 // same_frame at offset 1 = operand byte
		String problem = BytecodeCodeCheck.checkStackMapTable(midInstruction, 0, midInstruction.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 1});
		assertNotNull(problem, "a frame inside an instruction must be refused");
		assertTrue(problem.contains("not an instruction boundary"), "the refusal must name the reason: " + problem);
	}

	/** Reserved frame types and malformed verification types are rejected. */
	@Test
	void reservedFrameTypesAndVerificationTypesAreRejected() {
		byte[] reservedFrame = {0x00, 0x01, (byte) 0xF6};           // frame_type 246 is reserved
		assertNotNull(BytecodeCodeCheck.checkStackMapTable(reservedFrame, 0, reservedFrame.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 1}),
		 "a reserved frame type must be refused");

		// full_frame with one stack item whose tag is 9 (reserved)
		byte[] reservedTag = {0x00, 0x01, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x09};
		String problem = BytecodeCodeCheck.checkStackMapTable(reservedTag, 0, reservedTag.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 1});
		assertNotNull(problem, "a reserved verification type tag must be refused");
		assertTrue(problem.contains("reserved verification type tag"), "the refusal must name the reason: " + problem);
	}

	/** Object_variable_info must point at a Class entry; uninitialized_info at a {@code new} instruction. */
	@Test
	void verificationTypeOperandsAreValidated() {
		// full_frame: 0 locals, 1 stack item, tag 7 pointing at constant-pool entry 1 which is a Utf8 (tag 1)
		byte[] badPoolIndex = {0x00, 0x01, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x07, 0x00, 0x01};
		String problem = BytecodeCodeCheck.checkStackMapTable(badPoolIndex, 0, badPoolIndex.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 7});
		assertNotNull(problem, "an Object_variable_info that is not a Class entry must be refused");
		assertTrue(problem.contains("not a Class entry"), "the refusal must name the reason: " + problem);

		// full_frame: 1 stack item, tag 8 (uninitialized) pointing at offset 3, which is a return (0xB1) not a new
		byte[] badUninitialized = {0x00, 0x01, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x08, 0x00, 0x03};
		String uninit = BytecodeCodeCheck.checkStackMapTable(badUninitialized, 0, badUninitialized.length, 0, 5,
		 new boolean[]{true, false, false, true, false}, new int[]{0, 1, 1});
		assertNotNull(uninit, "an uninitialized_info pointing at a non-new instruction must be refused");
		assertTrue(uninit.contains("not a 'new' instruction"), "the refusal must name the reason: " + uninit);
	}

	/** Real-world control: a shipped agent class (lambda + branches, real frames) must still pass. */
	@Test
	void realShippedClassStillPassesTheInstructionAndStackMapGate() throws IOException {
		byte[] bytes;
		try (java.io.InputStream in = RemoldAgent.class.getResourceAsStream("RemoldAgent.class")) {
			assertNotNull(in, "precondition: the shipped class must be on the test classpath");
			bytes = in.readAllBytes();
		}

		assertNull(BytecodeCodeCheck.problem(bytes),
			"the gate must not reject real shipped bytecode (no false positives on frames/branches)");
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

	/** Returns the byte offset of the first {@code Code} attribute's instruction stream (after max_stack/max_locals/code_length). */
	private static int firstCodeStart(byte[] bytes) {
		// Walk past the single method's Code attribute header: find the last 0x00000002.. pattern or scan method attributes cleanly.
		int pos = 8;
		int poolCount = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
		pos += 2;
		int codeUtf8Index = -1;
		for (int i = 1; i < poolCount; i++) {
			int tag = bytes[pos++] & 0xFF;
			switch (tag) {
				case 1 -> {
					int len = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
					pos += 2;
					if (len == 4 && bytes[pos] == 'C' && bytes[pos + 1] == 'o'
					    && bytes[pos + 2] == 'd' && bytes[pos + 3] == 'e') {
						codeUtf8Index = i;
					}
					pos += len;
				}
				case 7, 8, 16, 19, 20 -> pos += 2;
				case 15 -> pos += 3;
				case 3, 4, 9, 10, 11, 12, 17, 18 -> pos += 4;
				case 5, 6 -> { pos += 8; i++; }
				default -> throw new IllegalStateException("unexpected tag " + tag);
			}
		}
		pos += 6; // access, this, super
		int ifaces = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
		pos += 2 + 2 * ifaces;
		int fields = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
		pos += 2;
		for (int f = 0; f < fields; f++) {
			pos += 6;
			int attrs = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
			pos += 2;
			for (int a = 0; a < attrs; a++) {
				int len = ((bytes[pos + 2] & 0xFF) << 24) | ((bytes[pos + 3] & 0xFF) << 16)
				        | ((bytes[pos + 4] & 0xFF) << 8) | (bytes[pos + 5] & 0xFF);
				pos += 6 + len;
			}
		}
		int methods = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
		pos += 2;
		for (int m = 0; m < methods; m++) {
			pos += 6;
			int attrs = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
			pos += 2;
			for (int a = 0; a < attrs; a++) {
				int nameIdx = ((bytes[pos] & 0xFF) << 8) | (bytes[pos + 1] & 0xFF);
				int len = ((bytes[pos + 2] & 0xFF) << 24) | ((bytes[pos + 3] & 0xFF) << 16)
				        | ((bytes[pos + 4] & 0xFF) << 8) | (bytes[pos + 5] & 0xFF);
				pos += 6;
				if (nameIdx == codeUtf8Index) {
					return pos + 8; // skip max_stack(2) + max_locals(2) + code_length(4)
				}
				pos += len;
			}
		}
		throw new IllegalStateException("no Code attribute found");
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
