package remold;

import java.nio.charset.StandardCharsets;

/**
 * Instruction-stream gate for bytes that are about to be handed to {@code Instrumentation.redefineClasses}.
 *
 * <p><b>Why this exists.</b> The entry gate's ASM pass ({@code ClassReader.accept(visitor, 0)}) only walks the
 * structure it is asked to visit: with a no-op {@link org.objectweb.asm.ClassVisitor} the method bodies are never
 * decoded, so a class file whose {@code Code} attribute contains an illegal opcode (e.g. {@code 0xCB}) passes every
 * earlier check — magic, constant pool, major, name, ASM structure — and reaches the JVM. On a stock JVM the
 * verifier then rejects it ({@code VerifyError}), but under JBR + {@code -XX:+AllowEnhancedClassRedefinition} the
 * class <b>is applied</b> and the first call into the bad body kills the process ({@code SIGSEGV} in the interpreter,
 * measured on JBR 21.0.8 / 25.0.4.1; corpus entry {@code B01-illegal-opcode}). "Not crashable" must therefore be
 * decided before {@code redefineClasses}, exactly like the structural checks.</p>
 *
 * <p><b>What this validates</b> (JVMS 4.7.3 {@code Code} + 6.5 instruction formats): every {@code Code} attribute's
 * instruction stream must decode exactly to its declared {@code code_length}; opcodes must be real (reserved
 * {@code 0xCA}-{@code 0xFF} rejected); switch padding/lengths and {@code wide} forms must be consistent; branch
 * targets must land inside the stream; explicit local-variable indices must stay below {@code max_locals}; and the
 * exception table must reference in-range offsets. Stack-map / type-flow verification is deliberately <b>not</b>
 * re-implemented here — the JVM verifier owns that, and a wrong re-implementation would reject valid classes.</p>
 *
 * <p>Fail-closed contract: any parse failure (out of bounds, unsupported structure) is reported as a problem, never
 * as "assume fine". Callers treat a non-null return value as "do not redefine".</p>
 */
final class BytecodeCodeCheck {

	private BytecodeCodeCheck() {}

	private static final byte[] CODE_NAME = "Code".getBytes(StandardCharsets.UTF_8);
	private static final byte[] STACK_MAP_NAME = "StackMapTable".getBytes(StandardCharsets.UTF_8);

	/** @return {@code null} when every {@code Code} attribute decodes cleanly; otherwise an English reason. */
	static String problem(byte[] bytes) {
		try {
			return scan(bytes);
		} catch (RuntimeException e) {
			// 走查器抛出的任何越界/非法项都收敛成拒绝：fail-closed，绝不让"没读完"变成"放行"。
			return "malformed instruction stream (" + e.getMessage() + ")";
		}
	}

	// ---------------------------------------------------------------- class file walk

	private static String scan(byte[] b) {
		Reader r = new Reader(b);
		if (b.length < 10) return "class file is too short for a header";
		r.pos = 8;
		int poolCount = r.u2();
		// Utf8 只记偏移/长度：判定按字节比较，不解码（与 RemoldAgent.walkClassFile 同一口径）。
		int[] utf8Offset = new int[poolCount];
		int[] utf8Length = new int[poolCount];
		int[] poolTag = new int[poolCount];
		java.util.Arrays.fill(utf8Offset, -1);
		for (int i = 1; i < poolCount; i++) {
			int tag = r.u1();
			poolTag[i] = tag;
			switch (tag) {
				case 1 -> { utf8Length[i] = r.u2(); utf8Offset[i] = r.pos; r.skip(utf8Length[i]); }
				case 7, 8, 16, 19, 20 -> r.skip(2);
				case 15 -> r.skip(3);
				case 3, 4, 9, 10, 11, 12, 17, 18 -> r.skip(4);
				case 5, 6 -> { r.skip(8); i++; }
				default -> throw new IllegalStateException("unknown constant pool tag " + tag + " at index " + i);
			}
		}
		r.skip(6); // access_flags, this_class, super_class
		int interfaces = r.u2();
		r.skip(2 * interfaces);

		int fields = r.u2();
		for (int i = 0; i < fields; i++) {
			r.skip(6);
			skipAttributes(r);
		}

		int methods = r.u2();
		for (int i = 0; i < methods; i++) {
			r.skip(6); // access_flags, name_index, descriptor_index
			int attributes = r.u2();
			for (int a = 0; a < attributes; a++) {
				int nameIndex = r.u2();
				long length = r.u4();
				if (length > Integer.MAX_VALUE - 8) {
					throw new IllegalStateException("attribute length " + length + " is implausible");
				}
				int attributeStart = r.pos;
				if (isCodeName(b, utf8Offset, utf8Length, nameIndex)) {
					String problem = checkCode(b, attributeStart, (int) length, utf8Offset, utf8Length, poolTag);
					if (problem != null) return "method #" + i + ": " + problem;
				}
				r.skip((int) length);
			}
		}
		return null;
	}

	private static boolean isCodeName(byte[] b, int[] offsets, int[] lengths, int index) {
		return isNamed(b, offsets, lengths, index, CODE_NAME);
	}

	private static boolean isNamed(byte[] b, int[] offsets, int[] lengths, int index, byte[] name) {
		if (index <= 0 || index >= offsets.length) return false;
		int offset = offsets[index];
		int length = lengths[index];
		if (offset < 0 || length != name.length) return false;
		for (int i = 0; i < length; i++) {
			if (b[offset + i] != name[i]) return false;
		}
		return true;
	}

	private static void skipAttributes(Reader r) {
		int attributes = r.u2();
		for (int a = 0; a < attributes; a++) {
			r.skip(2);
			long length = r.u4();
			if (length > Integer.MAX_VALUE - 8) throw new IllegalStateException("attribute length " + length + " is implausible");
			r.skip((int) length);
		}
	}

	// ---------------------------------------------------------------- Code attribute

	private static String checkCode(byte[] b, int start, int declaredLength,
	                                int[] utf8Offset, int[] utf8Length, int[] poolTag) {
		Reader r = new Reader(b);
		r.pos = start;
		r.skip(4); // max_stack, max_locals is read below
		r.pos = start + 2;
		int maxLocals = r.u2();
		int codeLength = r.u4AsInt();
		if (codeLength <= 0) return "code attribute declares an empty instruction stream";
		if (codeLength > 65535) return "code attribute declares " + codeLength + " bytes (JVMS limit is 65535)";
		int codeStart = r.pos;
		r.require(codeLength);
		int nestedStart = codeStart + codeLength;

		boolean[] instructionStarts = new boolean[codeLength];
		int pc = 0;
		while (pc < codeLength) {
			String problem = decodeOne(b, codeStart, codeLength, pc, maxLocals);
			if (problem != null) return problem;
			instructionStarts[pc] = true;
			pc = nextPc(b, codeStart, codeLength, pc);
		}
		if (pc != codeLength) return "instruction stream overruns code_length at offset " + pc;

		String boundaryProblem = checkTargetBoundaries(b, codeStart, codeLength, instructionStarts);
		if (boundaryProblem != null) return boundaryProblem;

		Reader t = new Reader(b);
		t.pos = nestedStart;
		int handlers = t.u2();
		for (int i = 0; i < handlers; i++) {
			int handlerStart = t.u2();
			int handlerEnd = t.u2();
			int handlerPc = t.u2();
			t.skip(2); // catch_type
			if (handlerStart >= handlerEnd || handlerEnd > codeLength) {
				return "exception table range [" + handlerStart + ", " + handlerEnd + ") is outside code_length "
				     + codeLength;
			}
			if (!instructionStarts[handlerStart]) {
				return "exception table start_pc " + handlerStart + " is not an instruction boundary";
			}
			if (handlerEnd < codeLength && !instructionStarts[handlerEnd]) {
				return "exception table end_pc " + handlerEnd + " is not an instruction boundary";
			}
			if (handlerPc >= codeLength) {
				return "exception handler pc " + handlerPc + " is outside code_length " + codeLength;
			}
			if (!instructionStarts[handlerPc]) {
				return "exception handler pc " + handlerPc + " is not an instruction boundary";
			}
		}
		int codeAttributes = t.u2();
		for (int i = 0; i < codeAttributes; i++) {
			int nestedName = t.u2();
			long nestedLength = t.u4();
			if (nestedLength > Integer.MAX_VALUE - 8) {
				throw new IllegalStateException("attribute length " + nestedLength + " is implausible");
			}
			int nestedAttributeStart = t.pos;
			if (isNamed(b, utf8Offset, utf8Length, nestedName, STACK_MAP_NAME)) {
				String problem = checkStackMapTable(b, nestedAttributeStart, (int) nestedLength, codeStart, codeLength,
				                                    instructionStarts, poolTag);
				if (problem != null) return problem;
			}
			t.skip((int) nestedLength);
		}
		if (t.pos > start + declaredLength) {
			return "code attribute overruns its declared length " + declaredLength;
		}
		return null;
	}

	/**
	 * Structural validation of a {@code StackMapTable} attribute (JVMS 4.7.4).
	 *
	 * <p><b>Scope</b>: entry formats, {@code offset_delta} accumulation, constant-pool indices and
	 * {@code uninitialized} offsets only. It deliberately does <b>not</b> re-run type inference — the JVM
	 * verifier owns that, and a second implementation would reject legal Kotlin/record/lambda shapes.</p>
	 *
	 * <p>Why it belongs here at all: a {@code StackMapTable} whose declared entry count or offsets run past
	 * {@code code_length} is another "parses fine, cannot be safely redefined" shape — the class-file reader
	 * happily builds it, and the enhanced redefinition path is what pays for it.</p>
	 */
	static String checkStackMapTable(byte[] b, int start, int declaredLength, int codeStart, int codeLength,
	                                         boolean[] instructionStarts, int[] poolTag) {
		Reader r = new Reader(b);
		r.pos = start;
		int entries = r.u2();
		if (entries > codeLength) {
			return "StackMapTable declares " + entries + " entries for a " + codeLength + "-byte method";
		}
		int previousOffset = -1;
		for (int i = 0; i < entries; i++) {
			int frameType = r.u1();
			int offsetDelta;
			int localsToRead;
			int stackToRead;
			if (frameType <= 63) {                       // same_frame
				offsetDelta = frameType;
				localsToRead = 0;
				stackToRead = 0;
			} else if (frameType <= 127) {               // same_locals_1_stack_item_frame
				offsetDelta = frameType - 64;
				localsToRead = 0;
				stackToRead = 1;
			} else if (frameType < 247) {
				return "StackMapTable entry #" + i + " uses reserved frame type " + frameType;
			} else if (frameType == 247) {               // same_locals_1_stack_item_frame_extended
				offsetDelta = r.u2();
				localsToRead = 0;
				stackToRead = 1;
			} else if (frameType <= 250) {               // chop_frame
				offsetDelta = r.u2();
				localsToRead = 0;
				stackToRead = 0;
			} else if (frameType == 251) {               // same_frame_extended
				offsetDelta = r.u2();
				localsToRead = 0;
				stackToRead = 0;
			} else if (frameType <= 254) {               // append_frame
				offsetDelta = r.u2();
				localsToRead = frameType - 251;
				stackToRead = 0;
			} else {                                     // full_frame: locals array comes BEFORE the stack count
				offsetDelta = r.u2();
				int locals = r.u2();
				for (int v = 0; v < locals; v++) {
					String problem = checkVerificationType(b, r, codeStart, codeLength, instructionStarts, poolTag, i);
					if (problem != null) return problem;
				}
				int stack = r.u2();
				for (int v = 0; v < stack; v++) {
					String problem = checkVerificationType(b, r, codeStart, codeLength, instructionStarts, poolTag, i);
					if (problem != null) return problem;
				}
				localsToRead = 0;
				stackToRead = 0;
			}
			for (int v = 0; v < localsToRead + stackToRead; v++) {
				String problem = checkVerificationType(b, r, codeStart, codeLength, instructionStarts, poolTag, i);
				if (problem != null) return problem;
			}
			int offset = previousOffset < 0 ? offsetDelta : previousOffset + offsetDelta + 1;
			if (offset < 0 || offset >= codeLength) {
				return "StackMapTable frame #" + i + " points at bytecode offset " + offset
				     + ", outside code_length " + codeLength;
			}
			if (!instructionStarts[offset]) {
				return "StackMapTable frame #" + i + " points at bytecode offset " + offset
				     + ", which is not an instruction boundary";
			}
			previousOffset = offset;
		}
		if (r.pos > start + declaredLength) {
			return "StackMapTable overruns its declared length " + declaredLength;
		}
		return null;
	}

	/** {@code verification_type_info}: tag 0..6 carry no operand, 7/8 carry a pool index / an offset. */
	static String checkVerificationType(byte[] b, Reader r, int codeStart, int codeLength,
	                                            boolean[] instructionStarts, int[] poolTag, int frame) {
		int tag = r.u1();
		if (tag <= 6) return null;
		if (tag == 7) {
			int index = r.u2();
			if (index <= 0 || index >= poolTag.length || poolTag[index] != 7) {
				return "StackMapTable frame #" + frame + " references constant-pool entry " + index
				     + ", which is not a Class entry";
			}
			return null;
		}
		if (tag == 8) {
			int offset = r.u2();
			if (offset >= codeLength || !instructionStarts[offset]) {
				return "StackMapTable frame #" + frame + " marks uninitialized value at offset " + offset
				     + ", which is not an instruction boundary inside the method";
			}
			if ((b[codeStart + offset] & 0xFF) != 0xBB) {
				return "StackMapTable frame #" + frame + " marks uninitialized value at offset " + offset
				     + ", which is not a 'new' instruction";
			}
			return null;
		}
		return "StackMapTable frame #" + frame + " has reserved verification type tag " + tag;
	}

	/** Validates one instruction; returns {@code null} when it is a legal JVMS instruction. */
	private static String decodeOne(byte[] b, int codeStart, int codeLength, int pc, int maxLocals) {
		int opcode = b[codeStart + pc] & 0xFF;
		if (opcode >= 0xCA) {
			// 0xCA breakpoint 与 0xCB-0xFF 保留/impdep：合法编译器永不生成，JVM 只在调试器里注入。
			return "reserved opcode 0x" + Integer.toHexString(opcode) + " at offset " + pc;
		}
		int size = fixedLength(opcode);
		switch (opcode) {
			case 0xAA -> { // tableswitch
				int pad = (4 - ((pc + 1) % 4)) % 4;
				int base = pc + 1 + pad;
				if (base + 12 > codeLength) return "truncated tableswitch at offset " + pc;
				int low = readInt(b, codeStart + base + 4);
				int high = readInt(b, codeStart + base + 8);
				if (high < low) return "tableswitch at offset " + pc + " has high " + high + " < low " + low;
				long length = (long) high - low + 1;
				if (length > codeLength) return "tableswitch at offset " + pc + " declares " + length + " targets";
				return checkSwitchTargets(b, codeStart, codeLength, pc, base, (int) length, true);
			}
			case 0xAB -> { // lookupswitch
				int pad = (4 - ((pc + 1) % 4)) % 4;
				int base = pc + 1 + pad;
				if (base + 8 > codeLength) return "truncated lookupswitch at offset " + pc;
				int pairs = readInt(b, codeStart + base + 4);
				if (pairs < 0) return "lookupswitch at offset " + pc + " has negative pair count";
				if (pairs > codeLength) return "lookupswitch at offset " + pc + " declares " + pairs + " pairs";
				return checkSwitchTargets(b, codeStart, codeLength, pc, base, pairs, false);
			}
			case 0xC4 -> { // wide
				if (pc + 1 >= codeLength) return "truncated wide at offset " + pc;
				int modified = b[codeStart + pc + 1] & 0xFF;
				boolean loadStore = (modified >= 0x15 && modified <= 0x19) || (modified >= 0x36 && modified <= 0x3A)
				                    || modified == 0xA9;
				if (modified == 0x84) {
					if (pc + 6 > codeLength) return "truncated wide at offset " + pc;
					int index = readU2(b, codeStart + pc + 2);
					if (index >= maxLocals) return "wide iinc index " + index + " >= max_locals " + maxLocals;
				} else if (loadStore) {
					if (pc + 4 > codeLength) return "truncated wide at offset " + pc;
					int index = readU2(b, codeStart + pc + 2);
					int slots = isTwoSlotLocal(modified) ? 2 : 1;
					if (index + slots > maxLocals) {
						return "wide local index " + index + (slots == 2 ? " (2-slot)" : "")
						     + " >= max_locals " + maxLocals + " at offset " + pc;
					}
				} else {
					return "wide at offset " + pc + " modifies illegal opcode 0x" + Integer.toHexString(modified);
				}
			}
			default -> {
				if (pc + size > codeLength) {
					return "truncated instruction 0x" + Integer.toHexString(opcode) + " at offset " + pc;
				}
			}
		}
		if (opcode >= 0x15 && opcode <= 0x19 || opcode >= 0x36 && opcode <= 0x3A || opcode == 0xA9) {
			int index = b[codeStart + pc + 1] & 0xFF;
			int slots = isTwoSlotLocal(opcode) ? 2 : 1;
			if (index + slots > maxLocals) {
				return "local index " + index + (slots == 2 ? " (2-slot)" : "")
				     + " >= max_locals " + maxLocals + " at offset " + pc;
			}
		}
		if (opcode == 0x84) {
			int index = b[codeStart + pc + 1] & 0xFF;
			if (index >= maxLocals) return "iinc index " + index + " >= max_locals " + maxLocals;
		}
		return checkJumpTarget(b, codeStart, codeLength, pc, opcode);
	}

	/** Switch target arrays (after the default target) must all land inside the stream. */
	private static String checkSwitchTargets(byte[] b, int codeStart, int codeLength, int pc, int base,
	                                         int count, boolean table) {
		int step = table ? 4 : 8;
		// tableswitch: base+0=default, base+4=low, base+8=high, base+12=first offset (stride 4)
		// lookupswitch: base+0=default, base+4=npairs, base+8=first match, base+12=first offset (stride 8)
		int first = base + 12;
		int defaultTarget = pc + readInt(b, codeStart + base);
		if (defaultTarget < 0 || defaultTarget >= codeLength) {
			return "switch default target " + defaultTarget + " is outside code_length " + codeLength
			     + " at offset " + pc;
		}
		for (int i = 0; i < count; i++) {
			int at = first + i * step;
			if (at + 4 > codeLength) return "truncated switch target table at offset " + pc;
			int target = pc + readInt(b, codeStart + at);
			if (target < 0 || target >= codeLength) {
				return "switch target " + target + " is outside code_length " + codeLength + " at offset " + pc;
			}
		}
		return null;
	}

	private static String checkJumpTarget(byte[] b, int codeStart, int codeLength, int pc, int opcode) {
		int target;
		if (opcode >= 0x99 && opcode <= 0xA8 || opcode == 0xC6 || opcode == 0xC7) {
			int at = codeStart + pc + 1;
			if (at + 2 > codeStart + codeLength) return "truncated branch at offset " + pc;
			target = pc + (short) ((b[at] & 0xFF) << 8 | (b[at + 1] & 0xFF));
		} else if (opcode == 0xC8 || opcode == 0xC9) {
			int at = codeStart + pc + 1;
			if (at + 4 > codeStart + codeLength) return "truncated wide branch at offset " + pc;
			target = pc + readInt(b, at);
		} else {
			return null;
		}
		if (target < 0 || target >= codeLength) {
			return "branch target " + target + " is outside code_length " + codeLength + " at offset " + pc;
		}
		return null;
	}

	/** {@code lload}, {@code dload}, {@code lstore}, {@code dstore} occupy two consecutive local slots. */
	private static boolean isTwoSlotLocal(int opcode) {
		return opcode == 0x16 || opcode == 0x18 || opcode == 0x37 || opcode == 0x39;
	}

	/**
	 * Pass 2 over a decoded instruction stream: every branch and switch target must land on an instruction boundary
	 * (JVMS 4.9.1), not inside the operand bytes of a multi-byte instruction.
	 */
	private static String checkTargetBoundaries(byte[] b, int codeStart, int codeLength, boolean[] instructionStarts) {
		int pc = 0;
		while (pc < codeLength) {
			int opcode = b[codeStart + pc] & 0xFF;
			if (opcode == 0xAA || opcode == 0xAB) {
				int pad = (4 - ((pc + 1) % 4)) % 4;
				int base = pc + 1 + pad;
				int defaultTarget = pc + readInt(b, codeStart + base);
				if (!instructionStarts[defaultTarget]) {
					return "switch default target " + defaultTarget + " is not an instruction boundary at offset " + pc;
				}
				boolean table = (opcode == 0xAA);
				int count = table
					? readInt(b, codeStart + base + 8) - readInt(b, codeStart + base + 4) + 1
					: readInt(b, codeStart + base + 4);
				int step = table ? 4 : 8;
				int first = base + 12;
				for (int i = 0; i < count; i++) {
					int target = pc + readInt(b, codeStart + first + i * step);
					if (!instructionStarts[target]) {
						return "switch target " + target + " is not an instruction boundary at offset " + pc;
					}
				}
			} else if (opcode >= 0x99 && opcode <= 0xA8 || opcode == 0xC6 || opcode == 0xC7) {
				int at = codeStart + pc + 1;
				int target = pc + (short) ((b[at] & 0xFF) << 8 | (b[at + 1] & 0xFF));
				if (!instructionStarts[target]) {
					return "branch target " + target + " is not an instruction boundary at offset " + pc;
				}
			} else if (opcode == 0xC8 || opcode == 0xC9) {
				int target = pc + readInt(b, codeStart + pc + 1);
				if (!instructionStarts[target]) {
					return "branch target " + target + " is not an instruction boundary at offset " + pc;
				}
			}
			pc = nextPc(b, codeStart, codeLength, pc);
		}
		return null;
	}

	/** Next pc after the instruction at {@code pc}; assumes {@link #decodeOne} already accepted it. */
	private static int nextPc(byte[] b, int codeStart, int codeLength, int pc) {
		int opcode = b[codeStart + pc] & 0xFF;
		return switch (opcode) {
			case 0xAA -> {
				int pad = (4 - ((pc + 1) % 4)) % 4;
				int base = pc + 1 + pad;
				int low = readInt(b, codeStart + base + 4);
				int high = readInt(b, codeStart + base + 8);
				yield base + 12 + 4 * (high - low + 1);
			}
			case 0xAB -> {
				int pad = (4 - ((pc + 1) % 4)) % 4;
				int base = pc + 1 + pad;
				int pairs = readInt(b, codeStart + base + 4);
				yield base + 8 + 8 * pairs;
			}
			case 0xC4 -> {
				int modified = b[codeStart + pc + 1] & 0xFF;
				yield pc + (modified == 0x84 ? 6 : 4);
			}
			default -> pc + fixedLength(opcode);
		};
	}

	/**
	 * Fixed instruction sizes (JVMS 6.5). Variable-length instructions ({@code tableswitch}, {@code lookupswitch},
	 * {@code wide}) are handled by the callers and never reach this table.
	 */
	private static int fixedLength(int opcode) {
		return switch (opcode) {
			case 0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38, 0x39, 0x3A,
			     0xA9, 0xBC -> 2;
			case 0x11, 0x13, 0x14, 0x84, 0x99, 0x9A, 0x9B, 0x9C, 0x9D, 0x9E, 0x9F, 0xA0, 0xA1, 0xA2,
			     0xA3, 0xA4, 0xA5, 0xA6, 0xA7, 0xA8, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xBB,
			     0xBD, 0xC0, 0xC1, 0xC6, 0xC7 -> 3;
			case 0xC5 -> 4;
			case 0xB9, 0xBA, 0xC8, 0xC9 -> 5;
			default -> 1;
		};
	}

	private static int readU2(byte[] b, int at) {
		if (at + 2 > b.length) throw new IllegalStateException("read past end at " + at);
		return (b[at] & 0xFF) << 8 | (b[at + 1] & 0xFF);
	}

	private static int readInt(byte[] b, int at) {
		if (at + 4 > b.length) throw new IllegalStateException("read past end at " + at);
		return (b[at] & 0xFF) << 24 | (b[at + 1] & 0xFF) << 16 | (b[at + 2] & 0xFF) << 8 | (b[at + 3] & 0xFF);
	}

	/** Bounds-checked cursor over the raw class file. */
	private static final class Reader {
		private final byte[] bytes;
		private int pos;

		Reader(byte[] bytes) {
			this.bytes = bytes;
		}

		int u1() {
			require(1);
			return bytes[pos++] & 0xFF;
		}

		int u2() {
			require(2);
			int value = (bytes[pos] & 0xFF) << 8 | (bytes[pos + 1] & 0xFF);
			pos += 2;
			return value;
		}

		long u4() {
			require(4);
			long value = (long) (bytes[pos] & 0xFF) << 24 | (bytes[pos + 1] & 0xFF) << 16
			              | (bytes[pos + 2] & 0xFF) << 8 | (bytes[pos + 3] & 0xFF);
			pos += 4;
			return value & 0xFFFFFFFFL;
		}

		int u4AsInt() {
			long value = u4();
			if (value > Integer.MAX_VALUE) throw new IllegalStateException("length " + value + " is implausible");
			return (int) value;
		}

		void skip(int count) {
			if (count < 0) throw new IllegalStateException("negative skip " + count);
			require(count);
			pos += count;
		}

		void require(int count) {
			if (pos + count > bytes.length) {
				throw new IllegalStateException("read past end of class file (" + (pos + count) + " > " + bytes.length + ")");
			}
		}
	}
}
