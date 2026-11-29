package probe;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal class-file reader used by the runtime-cache probe.
 *
 * <p>It extracts exactly what the product-side member-drift comparison reads — the class-level
 * {@code Signature} attribute and, per field/method key of {@code name + descriptor}, the member
 * {@code Signature} attribute — without pulling ASM onto the probe classpath. Annotation attributes
 * are not parsed; the fixtures used here carry none, so the comparison below is limited to
 * {@code Signature} and that limitation is stated in the probe README.</p>
 */
final class ClassInfo {
	/** Internal name of the class (e.g. {@code probe/Sig}). */
	final String name;
	/** Internal name of the superclass, or {@code null} for {@code java/lang/Object}. */
	final String superName;
	/** Class-level generic {@code Signature}, or {@code null} when the attribute is absent. */
	final String classSignature;
	/** Field key (name + descriptor) -> member {@code Signature} (empty string when absent). */
	final Map<String, String> fields;
	/** Method key (name + descriptor) -> member {@code Signature} (empty string when absent). */
	final Map<String, String> methods;

	private ClassInfo(String name, String superName, String classSignature,
			Map<String, String> fields, Map<String, String> methods) {
		this.name = name;
		this.superName = superName;
		this.classSignature = classSignature;
		this.fields = fields;
		this.methods = methods;
	}

	static ClassInfo parse(byte[] bytes) throws IOException {
		DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
		if (in.readInt() != 0xCAFEBABE) {
			throw new IOException("not a class file");
		}
		in.readUnsignedShort();
		in.readUnsignedShort();
		int cpCount = in.readUnsignedShort();
		String[] utf8 = new String[cpCount];
		int[] classNames = new int[cpCount];
		for (int i = 1; i < cpCount; i++) {
			int tag = in.readUnsignedByte();
			switch (tag) {
				case 1:
					utf8[i] = in.readUTF();
					break;
				case 7:
					classNames[i] = in.readUnsignedShort();
					break;
				case 8:
				case 16:
				case 19:
				case 20:
					in.skipBytes(2);
					break;
				case 15:
					in.skipBytes(3);
					break;
				case 3:
				case 4:
				case 9:
				case 10:
				case 11:
				case 12:
				case 17:
				case 18:
					in.skipBytes(4);
					break;
				case 5:
				case 6:
					in.skipBytes(8);
					i++;
					break;
				default:
					throw new IOException("unknown constant pool tag " + tag + " at index " + i);
			}
		}
		in.readUnsignedShort();
		String name = utf8[resolve(utf8, classNames, in.readUnsignedShort())];
		int superIndex = in.readUnsignedShort();
		String superName = superIndex == 0 ? null : utf8[resolve(utf8, classNames, superIndex)];
		int interfaceCount = in.readUnsignedShort();
		for (int i = 0; i < interfaceCount; i++) {
			in.readUnsignedShort();
		}
		Map<String, String> fields = readMembers(in, utf8);
		Map<String, String> methods = readMembers(in, utf8);
		String classSignature = readSignatureAttribute(in, utf8);
		return new ClassInfo(name, superName, classSignature, fields, methods);
	}

	private static int resolve(String[] utf8, int[] classNames, int classIndex) throws IOException {
		int utf8Index = classNames[classIndex];
		if (utf8Index <= 0 || utf8Index >= utf8.length) {
			throw new IOException("bad class constant index " + classIndex);
		}
		return utf8Index;
	}

	private static Map<String, String> readMembers(DataInputStream in, String[] utf8) throws IOException {
		int count = in.readUnsignedShort();
		Map<String, String> members = new LinkedHashMap<>();
		for (int i = 0; i < count; i++) {
			in.readUnsignedShort();
			String memberName = utf8[in.readUnsignedShort()];
			String descriptor = utf8[in.readUnsignedShort()];
			String signature = readSignatureAttribute(in, utf8);
			members.put(memberName + descriptor, signature == null ? "" : signature);
		}
		return members;
	}

	private static String readSignatureAttribute(DataInputStream in, String[] utf8) throws IOException {
		int count = in.readUnsignedShort();
		String signature = null;
		for (int i = 0; i < count; i++) {
			String attributeName = utf8[in.readUnsignedShort()];
			int length = in.readInt();
			if ("Signature".equals(attributeName)) {
				signature = utf8[in.readUnsignedShort()];
			} else {
				in.skipBytes(length);
			}
		}
		return signature;
	}
}
