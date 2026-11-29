package remold.adversarial;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Read-only structural index of a class file: constant pool, members, attributes and the exact
 * byte offsets the T10 corpus generator patches.
 *
 * <p>This is <b>not</b> a validator and deliberately not a class-file library: it walks the
 * structure with explicit bounds checks and throws {@link Malformed} the moment the declared
 * sizes do not fit the actual bytes. That is exactly the signal several corpus entries need
 * ("declared {@code attribute_length} lies about the payload"), and it is also what the JUnit
 * structural checks assert against the committed payloads.</p>
 *
 * <p>Offsets are absolute positions in the payload byte array, so {@link RejectBytes#patchU2}
 * can express a mutation as "the {@code this_class} u2" instead of "byte 214 of this particular
 * javac build".</p>
 */
public final class RejectClassFile {

	/** Structural walk hit a declared size that does not fit the bytes it claims to describe. */
	public static final class Malformed extends RuntimeException {
		private final int offset;

		public Malformed(String message, int offset) {
			super(message + " (offset " + offset + ")");
			this.offset = offset;
		}

		public int offset() {
			return offset;
		}
	}

	/** One {@code attribute_info} preceded by its name/len header. */
	public static final class Attr {
		public final String name;
		public final int nameIndex;
		public final int headerOffset;
		public final int lenOffset;
		public final int payloadOffset;
		public final int length;

		Attr(String name, int nameIndex, int headerOffset, int lenOffset, int payloadOffset, int length) {
			this.name = name;
			this.nameIndex = nameIndex;
			this.headerOffset = headerOffset;
			this.lenOffset = lenOffset;
			this.payloadOffset = payloadOffset;
			this.length = length;
		}

		@Override
		public String toString() {
			return name + "[" + length + "@" + payloadOffset + "]";
		}
	}

	/** One {@code field_info} / {@code method_info}. */
	public static final class Member {
		public final String kind;
		public final int accessOffset;
		public final int accessFlags;
		public final String name;
		public final String desc;
		public final int nameIndexOffset;
		public final int nameIndex;
		public final int descIndexOffset;
		public final int descIndex;
		public final int attributesCountOffset;
		public final List<Attr> attributes;
		private Code code;

		Member(String kind, int accessOffset, int accessFlags, String name, int nameIndexOffset, int nameIndex,
		       String desc, int descIndexOffset, int descIndex, int attributesCountOffset, List<Attr> attributes) {
			this.kind = kind;
			this.accessOffset = accessOffset;
			this.accessFlags = accessFlags;
			this.name = name;
			this.nameIndexOffset = nameIndexOffset;
			this.nameIndex = nameIndex;
			this.desc = desc;
			this.descIndexOffset = descIndexOffset;
			this.descIndex = descIndex;
			this.attributesCountOffset = attributesCountOffset;
			this.attributes = Collections.unmodifiableList(attributes);
		}

		public Attr attribute(String attributeName) {
			for (Attr attr : attributes) {
				if (attr.name.equals(attributeName)) return attr;
			}
			return null;
		}

		/** The parsed {@code Code} attribute, or {@code null} for fields / abstract methods. */
		public Code code() {
			return code;
		}

		@Override
		public String toString() {
			return kind + " " + name + desc;
		}
	}

	/** Offsets inside a method's {@code Code} attribute. */
	public static final class Code {
		public final Attr attr;
		public final int maxStackOffset;
		public final int maxLocalsOffset;
		public final int codeLengthOffset;
		public final int codeOffset;
		public final int codeLength;
		public final int exceptionCountOffset;
		public final int exceptionTableOffset;
		public final int attributesCountOffset;
		public final List<Attr> attributes;

		Code(Attr attr, int maxStackOffset, int maxLocalsOffset, int codeLengthOffset, int codeOffset, int codeLength,
		     int exceptionCountOffset, int exceptionTableOffset, int attributesCountOffset, List<Attr> attributes) {
			this.attr = attr;
			this.maxStackOffset = maxStackOffset;
			this.maxLocalsOffset = maxLocalsOffset;
			this.codeLengthOffset = codeLengthOffset;
			this.codeOffset = codeOffset;
			this.codeLength = codeLength;
			this.exceptionCountOffset = exceptionCountOffset;
			this.exceptionTableOffset = exceptionTableOffset;
			this.attributesCountOffset = attributesCountOffset;
			this.attributes = Collections.unmodifiableList(attributes);
		}

		public Attr attribute(String attributeName) {
			for (Attr a : attributes) {
				if (a.name.equals(attributeName)) return a;
			}
			return null;
		}
	}

	public final byte[] bytes;
	/** Offset of {@code this_class} (u2) in the header that follows the constant pool. */
	public final int thisClassIndexOffset;
	public final int thisClassIndex;
	public final String thisName;
	public final int superClassIndexOffset;
	public final int superClassIndex;
	public final int poolCountOffset;
	public final int poolCount;
	public final int poolEnd;
	public final int major;
	public final int minor;
	public final int accessFlagsOffset;
	public final int accessFlags;
	public final int fieldsCountOffset;
	public final List<Member> fields;
	public final int methodsCountOffset;
	public final List<Member> methods;
	public final int attributesCountOffset;
	public final List<Attr> attributes;
	/** Every {@code CONSTANT_Utf8} entry: pool index → decoded value (for defect descriptions). */
	public final List<String> utf8;
	/** Every {@code CONSTANT_Utf8} entry: pool index → payload offset ({@code -1} for non-Utf8 slots). */
	public final List<Integer> utf8Offset;
	/** Every {@code CONSTANT_Utf8} entry: pool index → payload length ({@code -1} for non-Utf8 slots). */
	public final List<Integer> utf8Length;
	/** Pool index → raw entry tag (for descriptions only). */
	public final List<Integer> tags;

	private RejectClassFile(Builder b) {
		this.bytes = b.bytes;
		this.thisClassIndexOffset = b.thisClassIndexOffset;
		this.thisClassIndex = b.thisClassIndex;
		this.thisName = b.thisName;
		this.superClassIndexOffset = b.superClassIndexOffset;
		this.superClassIndex = b.superClassIndex;
		this.poolCountOffset = 8;
		this.poolCount = b.poolCount;
		this.poolEnd = b.poolEnd;
		this.major = b.major;
		this.minor = b.minor;
		this.accessFlagsOffset = b.accessFlagsOffset;
		this.accessFlags = b.accessFlags;
		this.fieldsCountOffset = b.fieldsCountOffset;
		this.fields = Collections.unmodifiableList(b.fields);
		this.methodsCountOffset = b.methodsCountOffset;
		this.methods = Collections.unmodifiableList(b.methods);
		this.attributesCountOffset = b.attributesCountOffset;
		this.attributes = Collections.unmodifiableList(b.attributes);
		this.utf8 = Collections.unmodifiableList(b.utf8);
		this.utf8Offset = Collections.unmodifiableList(b.utf8Offset);
		this.utf8Length = Collections.unmodifiableList(b.utf8Length);
		this.tags = Collections.unmodifiableList(b.tags);
	}

	/** Walks the class file; throws {@link Malformed} when a declared size does not fit. */
	public static RejectClassFile scan(byte[] bytes) {
		return new Builder(bytes).build();
	}

	public Member method(String name, String desc) {
		for (Member m : methods) {
			if (m.name.equals(name) && m.desc.equals(desc)) return m;
		}
		return null;
	}

	public Member methodNamed(String name) {
		for (Member m : methods) {
			if (m.name.equals(name)) return m;
		}
		return null;
	}

	public Member field(String name) {
		for (Member m : fields) {
			if (m.name.equals(name)) return m;
		}
		return null;
	}

	public Attr classAttribute(String name) {
		for (Attr attr : attributes) {
			if (attr.name.equals(name)) return attr;
		}
		return null;
	}

	/** Payload offset of pool entry {@code index} when it is a Utf8 entry, else {@code -1}. */
	public int utf8PayloadOffset(int index) {
		if (index <= 0 || index >= utf8Offset.size()) return -1;
		return utf8Offset.get(index);
	}

	/** Payload length of pool entry {@code index} when it is a Utf8 entry, else {@code -1}. */
	public int utf8PayloadLength(int index) {
		if (index <= 0 || index >= utf8Length.size()) return -1;
		return utf8Length.get(index);
	}

	/** Payload offset of the first Utf8 entry whose text equals {@code text}, or {@code -1}. */
	public int utf8PayloadOffsetOf(String text) {
		return utf8PayloadOffset(utf8Index(text));
	}

	/** Pool index of the first {@code CONSTANT_Utf8} equal to {@code text}, or {@code -1}. */
	public int utf8Index(String text) {
		for (int i = 1; i < utf8.size(); i++) {
			if (text.equals(utf8.get(i))) return i;
		}
		return -1;
	}

	/** Internal binary name of the class ({@code probe/victim/Victim}), or {@code null} if unresolvable. */
	public static String internalName(byte[] bytes) {
		try {
			return scan(bytes).thisName;
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** Parser state; {@code build()} materialises the immutable index. */
	private static final class Builder {
		final byte[] bytes;
		int minor;
		int major;
		int poolCount;
		int poolEnd;
		int thisClassIndexOffset;
		int thisClassIndex;
		String thisName;
		int superClassIndexOffset;
		int superClassIndex;
		int accessFlagsOffset;
		int accessFlags;
		int fieldsCountOffset;
		int methodsCountOffset;
		int attributesCountOffset;
		final List<Member> fields = new ArrayList<>();
		final List<Member> methods = new ArrayList<>();
		final List<Attr> attributes = new ArrayList<>();
		final List<String> utf8 = new ArrayList<>();
		final List<Integer> tags = new ArrayList<>();
		/** Pool index → {@code CONSTANT_Class.name_index}. */
		final List<Integer> classNames = new ArrayList<>();
		/** Pool index → raw Utf8 bytes offset/length (Java modified UTF-8, decoded leniently for messages). */
		final List<Integer> utf8Offset = new ArrayList<>();
		final List<Integer> utf8Length = new ArrayList<>();

		Builder(byte[] bytes) {
			this.bytes = bytes;
		}

		RejectClassFile build() {
			if (bytes == null) throw new Malformed("null payload", 0);
			if (bytes.length < 8) throw new Malformed("shorter than the 8-byte class header", 0);
			if (RejectBytes.u4(bytes, 0) != 0xCAFEBABE) {
				throw new Malformed("bad magic " + RejectBytes.hexU2(bytes, 0) + RejectBytes.hexU2(bytes, 2), 0);
			}
			minor = RejectBytes.u2(bytes, 4);
			major = RejectBytes.u2(bytes, 6);
			poolCount = RejectBytes.u2(bytes, 8);
			if (poolCount < 1) throw new Malformed("constant pool count " + poolCount + " is empty", 8);
			readPool();
			accessFlagsOffset = poolEnd;
			accessFlags = u2(accessFlagsOffset, "access_flags");
			thisClassIndexOffset = poolEnd + 2;
			thisClassIndex = u2(thisClassIndexOffset, "this_class");
			if (thisClassIndex <= 0 || thisClassIndex >= poolCount) {
				throw new Malformed("this_class index " + thisClassIndex + " outside the constant pool", thisClassIndexOffset);
			}
			thisName = classNameAt(thisClassIndex, thisClassIndexOffset);
			superClassIndexOffset = poolEnd + 4;
			superClassIndex = u2(superClassIndexOffset, "super_class");
			int at = poolEnd + 6;
			int interfacesCount = u2(at, "interfaces_count");
			at += 2 + interfacesCount * 2;
			fieldsCountOffset = at;
			int fieldCount = u2(at, "fields_count");
			at += 2;
			if (fieldCount > 0xFFFF) throw new Malformed("fields_count " + fieldCount + " out of u2 range", fieldsCountOffset);
			for (int i = 0; i < fieldCount; i++) {
				at = readMember(at, "field", fields);
			}
			methodsCountOffset = at;
			int methodCount = u2(at, "methods_count");
			at += 2;
			for (int i = 0; i < methodCount; i++) {
				at = readMember(at, "method", methods);
			}
			attributesCountOffset = at;
			at = readAttributes(at, attributes);
			if (at != bytes.length) {
				throw new Malformed("trailing bytes after the class structure: index " + at + " of " + bytes.length, at);
			}
			return new RejectClassFile(this);
		}

		private void readPool() {
			utf8.add(null); // index 0 is not addressable
			tags.add(0);
			classNames.add(-1);
			utf8Offset.add(-1);
			utf8Length.add(-1);
			int pos = 10;
			for (int i = 1; i < poolCount; i++) {
				int tag = u1(pos, "tag of constant #" + i);
				pos++;
				int size;
				int nameIndex = -1;
				switch (tag) {
					case 1: { // Utf8
						int length = u2(pos, "Utf8 length of constant #" + i);
						pos += 2;
						require(pos, length, "Utf8 payload of constant #" + i);
						addPoolEntry(tag, nameIndex);
						utf8.set(i, new String(bytes, pos, length, StandardCharsets.ISO_8859_1));
						utf8Offset.set(i, pos);
						utf8Length.set(i, length);
						pos += length;
						continue;
					}
					case 7: // Class
						nameIndex = u2(pos, "name index of constant #" + i);
						size = 2;
						break;
					case 8: case 16: case 19: case 20: // String / MethodType / Module / Package
						size = 2;
						break;
					case 15: // MethodHandle
						size = 3;
						break;
					case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18:
						size = 4;
						break;
					case 5: case 6: // Long / Double take two slots
						size = 8;
						break;
					default:
						throw new Malformed("unknown constant pool tag " + tag + " at constant #" + i, pos - 1);
				}
				require(pos, size, "constant #" + i);
				addPoolEntry(tag, nameIndex);
				pos += size;
				if (tag == 5 || tag == 6) {
					addPoolEntry(0, -1);
					i++;
				}
			}
			poolEnd = pos;
		}

		private void addPoolEntry(int tag, int nameIndex) {
			tags.add(tag);
			classNames.add(nameIndex);
			utf8.add(null);
			utf8Offset.add(-1);
			utf8Length.add(-1);
		}

		private String classNameAt(int classIndex, int where) {
			int nameIdx = classNames.get(classIndex);
			if (nameIdx <= 0) throw new Malformed("constant #" + classIndex + " is not a CONSTANT_Class", where);
			String name = poolUtf8(nameIdx);
			if (name == null) throw new Malformed("CONSTANT_Class #" + classIndex + " does not name a Utf8 entry", where);
			return name;
		}

		private String poolUtf8(int index) {
			if (index <= 0 || index >= utf8.size()) return null;
			return utf8.get(index);
		}

		private int readMember(int at, String kind, List<Member> into) {
			int accessOffset = at;
			int access = u2(at, kind + " access_flags");
			int nameIndexOffset = at + 2;
			int nameIndex = u2(nameIndexOffset, kind + " name_index");
			int descIndexOffset = at + 4;
			int descIndex = u2(descIndexOffset, kind + " descriptor_index");
			int attributesCountOffset = at + 6;
			int attrCount = u2(attributesCountOffset, kind + " attributes_count");
			at += 8;
			List<Attr> attrs = new ArrayList<>(attrCount);
			at = readAttributesInto(at, attrCount, attrs);
			String name = poolUtf8(nameIndex);
			String desc = poolUtf8(descIndex);
			if (name == null) throw new Malformed(kind + " name_index " + nameIndex + " is not a Utf8 entry", nameIndexOffset);
			if (desc == null) throw new Malformed(kind + " descriptor_index " + descIndex + " is not a Utf8 entry", descIndexOffset);
			Member member = new Member(kind, accessOffset, access, name, nameIndexOffset, nameIndex,
				desc, descIndexOffset, descIndex, attributesCountOffset, attrs);
			for (Attr attr : attrs) {
				if (attr.name.equals("Code") && kind.equals("method")) {
					member.code = readCode(attr);
					break;
				}
			}
			into.add(member);
			return at;
		}

		private Code readCode(Attr attr) {
			int at = attr.payloadOffset;
			int maxStackOffset = at;
			u2(maxStackOffset, "Code.max_stack");
			int maxLocalsOffset = at + 2;
			u2(maxLocalsOffset, "Code.max_locals");
			int codeLengthOffset = at + 4;
			int codeLength = u4(codeLengthOffset, "Code.code_length");
			require(codeLengthOffset + 4, codeLength, "Code.code[]");
			int codeOffset = codeLengthOffset + 4;
			int pos = codeOffset + codeLength;
			int exceptionCountOffset = pos;
			int exceptionCount = u2(pos, "Code.exception_table_length");
			require(exceptionCountOffset + 2, exceptionCount * 8L, "Code.exception_table");
			int exceptionTableOffset = exceptionCountOffset + 2;
			pos = exceptionTableOffset + exceptionCount * 8;
			int attributesCountOffset = pos;
			int attrCount = u2(pos, "Code.attributes_count");
			pos += 2;
			List<Attr> attrs = new ArrayList<>(attrCount);
			pos = readAttributesInto(pos, attrCount, attrs);
			if (pos > attr.payloadOffset + attr.length) {
				throw new Malformed("Code attribute body overruns its declared attribute_length", attr.lenOffset);
			}
			return new Code(attr, maxStackOffset, maxLocalsOffset, codeLengthOffset, codeOffset, codeLength,
				exceptionCountOffset, exceptionTableOffset, attributesCountOffset, attrs);
		}

		private int readAttributes(int at, List<Attr> into) {
			int count = u2(at, "attributes_count");
			return readAttributesInto(at + 2, count, into);
		}

		private int readAttributesInto(int at, int count, List<Attr> into) {
			for (int i = 0; i < count; i++) {
				int headerOffset = at;
				int nameIndex = u2(at, "attribute_name_index");
				int lenOffset = at + 2;
				int length = u4(lenOffset, "attribute_length");
				int payloadOffset = at + 6;
				if (length < 0 || (long) payloadOffset + length > bytes.length) {
					throw new Malformed("attribute #" + i + " declares length " + (length & 0xFFFFFFFFL)
						+ " but only " + (bytes.length - payloadOffset) + " byte(s) remain", lenOffset);
				}
				String name = poolUtf8(nameIndex);
				if (name == null) name = "<pool#" + nameIndex + ">";
				into.add(new Attr(name, nameIndex, headerOffset, lenOffset, payloadOffset, length));
				at = payloadOffset + length;
			}
			return at;
		}

		private int u1(int offset, String what) {
			require(offset, 1, what);
			return bytes[offset] & 0xFF;
		}

		private int u2(int offset, String what) {
			require(offset, 2, what);
			return RejectBytes.u2(bytes, offset);
		}

		private int u4(int offset, String what) {
			require(offset, 4, what);
			return RejectBytes.u4(bytes, offset);
		}

		private void require(int offset, long length, String what) {
			if (offset < 0 || length < 0 || offset + length > bytes.length) {
				throw new Malformed("truncated while reading " + what + ": needs " + length
					+ " byte(s) at " + offset + ", file length " + bytes.length, offset);
			}
		}
	}
}
