package remold.ref.migration;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Deterministic canonical Schema Fingerprint for Custom Migration bindings
 * ({@code docs/initfix/15-custom-migration-design.md} §3.1).
 *
 * <p>Covers all non-static, non-synthetic instance fields across the class and its non-Object
 * superclass chain, ordered root-to-leaf and lexicographically by field name within each layer.
 * Method body changes, comments, line numbers, and field reordering do not perturb the fingerprint.</p>
 */
public final class SchemaFingerprint {

	private static final String OBJECT_INTERNAL = "java/lang/Object";
	private static final char[] HEX = "0123456789abcdef".toCharArray();

	private SchemaFingerprint() { }

	public static final class FieldSpec {
		private final String ownerInternal;
		private final String name;
		private final String desc;
		private final boolean isFinal;

		public FieldSpec(String ownerInternal, String name, String desc, boolean isFinal) {
			this.ownerInternal = ownerInternal;
			this.name = name;
			this.desc = desc;
			this.isFinal = isFinal;
		}

		public String ownerInternal() { return ownerInternal; }
		public String name() { return name; }
		public String desc() { return desc; }
		public boolean isFinal() { return isFinal; }

		public String signature() {
			return name + ":" + desc;
		}

		public String canonicalLine() {
			return ownerInternal + "#" + name + ":" + desc + ":" + (isFinal ? "F" : "M");
		}
	}

	public static final class FieldDiff {
		private final Map<String, FieldSpec> oldFields;
		private final Map<String, FieldSpec> newFields;
		private final Map<String, FieldSpec> added;
		private final Map<String, FieldSpec> removed;
		private final Map<String, FieldSpec> typeChanged;

		FieldDiff(Map<String, FieldSpec> oldFields, Map<String, FieldSpec> newFields,
		          Map<String, FieldSpec> added, Map<String, FieldSpec> removed,
		          Map<String, FieldSpec> typeChanged) {
			this.oldFields = Collections.unmodifiableMap(oldFields);
			this.newFields = Collections.unmodifiableMap(newFields);
			this.added = Collections.unmodifiableMap(added);
			this.removed = Collections.unmodifiableMap(removed);
			this.typeChanged = Collections.unmodifiableMap(typeChanged);
		}

		public Map<String, FieldSpec> oldFields() { return oldFields; }
		public Map<String, FieldSpec> newFields() { return newFields; }
		public Map<String, FieldSpec> added() { return added; }
		public Map<String, FieldSpec> removed() { return removed; }
		public Map<String, FieldSpec> typeChanged() { return typeChanged; }
	}

	/** Computes canonical SHA-256 hex fingerprint for a standalone class (no superclass resolver). */
	public static String compute(byte[] classBytes) {
		return compute(classBytes, null);
	}

	/**
	 * Computes canonical SHA-256 hex fingerprint across {@code classBytes} and any resolvable
	 * non-Object superclasses.
	 */
	public static String compute(byte[] classBytes, Function<String, byte[]> superResolver) {
		String canonical = canonicalText(classBytes, superResolver);
		return sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
	}

	public static String canonicalText(byte[] classBytes, Function<String, byte[]> superResolver) {
		Objects.requireNonNull(classBytes, "classBytes");
		List<ClassNode> hierarchy = loadHierarchyRootToLeaf(classBytes, superResolver);
		StringBuilder sb = new StringBuilder();
		for (ClassNode cn : hierarchy) {
			List<FieldSpec> fields = declaredInstanceFieldList(cn);
			fields.sort(Comparator.comparing(FieldSpec::name));
			for (FieldSpec f : fields) {
				if (sb.length() > 0) sb.append('\n');
				sb.append(f.canonicalLine());
			}
		}
		return sb.toString();
	}

	/** Extracts declared non-static, non-synthetic instance fields keyed by field name. */
	public static Map<String, FieldSpec> extractDeclaredInstanceFields(byte[] classBytes) {
		ClassNode cn = parse(classBytes);
		Map<String, FieldSpec> map = new LinkedHashMap<>();
		for (FieldSpec spec : declaredInstanceFieldList(cn)) {
			map.put(spec.name(), spec);
		}
		return Collections.unmodifiableMap(map);
	}

	/**
	 * Extracts all non-static, non-synthetic instance fields visible across the class hierarchy
	 * (subclass field shadows same-named superclass field in the returned map).
	 */
	public static Map<String, FieldSpec> extractHierarchyInstanceFields(
		byte[] classBytes, Function<String, byte[]> superResolver
	) {
		List<ClassNode> hierarchy = loadHierarchyRootToLeaf(classBytes, superResolver);
		Map<String, FieldSpec> map = new LinkedHashMap<>();
		for (ClassNode cn : hierarchy) {
			for (FieldSpec spec : declaredInstanceFieldList(cn)) {
				map.put(spec.name(), spec);
			}
		}
		return Collections.unmodifiableMap(map);
	}

	/** Computes declared instance-field diff between old and new class bytecode. */
	public static FieldDiff diffDeclaredInstanceFields(byte[] oldBytes, byte[] newBytes) {
		Map<String, FieldSpec> oldF = extractDeclaredInstanceFields(oldBytes);
		Map<String, FieldSpec> newF = extractDeclaredInstanceFields(newBytes);
		Map<String, FieldSpec> added = new LinkedHashMap<>();
		Map<String, FieldSpec> removed = new LinkedHashMap<>();
		Map<String, FieldSpec> typeChanged = new LinkedHashMap<>();

		for (Map.Entry<String, FieldSpec> e : newF.entrySet()) {
			FieldSpec prev = oldF.get(e.getKey());
			if (prev == null) {
				added.put(e.getKey(), e.getValue());
			} else if (!prev.desc().equals(e.getValue().desc())) {
				typeChanged.put(e.getKey(), e.getValue());
			}
		}
		for (Map.Entry<String, FieldSpec> e : oldF.entrySet()) {
			if (!newF.containsKey(e.getKey())) {
				removed.put(e.getKey(), e.getValue());
			}
		}
		return new FieldDiff(oldF, newF, added, removed, typeChanged);
	}

	private static List<ClassNode> loadHierarchyRootToLeaf(
		byte[] classBytes, Function<String, byte[]> superResolver
	) {
		List<ClassNode> leafToRoot = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		ClassNode current = parse(classBytes);
		while (current != null && seen.add(current.name)) {
			leafToRoot.add(current);
			String sup = current.superName;
			if (sup == null || OBJECT_INTERNAL.equals(sup) || superResolver == null) {
				break;
			}
			byte[] supBytes = superResolver.apply(sup);
			if (supBytes == null || supBytes.length == 0) {
				break;
			}
			current = parse(supBytes);
		}
		Collections.reverse(leafToRoot);
		return leafToRoot;
	}

	private static List<FieldSpec> declaredInstanceFieldList(ClassNode cn) {
		List<FieldSpec> list = new ArrayList<>();
		if (cn.fields == null) return list;
		for (FieldNode f : cn.fields) {
			if ((f.access & Opcodes.ACC_STATIC) != 0) continue;
			if ((f.access & Opcodes.ACC_SYNTHETIC) != 0) continue;
			if (StageAMigrationSkeleton.MIGRATION_GEN_FIELD.equals(f.name)) continue;
			boolean isFinal = (f.access & Opcodes.ACC_FINAL) != 0;
			list.add(new FieldSpec(cn.name, f.name, f.desc, isFinal));
		}
		return list;
	}

	private static ClassNode parse(byte[] bytes) {
		ClassNode cn = new ClassNode();
		new ClassReader(bytes).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return cn;
	}

	private static String sha256Hex(byte[] data) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
			char[] out = new char[digest.length * 2];
			for (int i = 0; i < digest.length; i++) {
				int b = digest[i] & 0xFF;
				out[i * 2] = HEX[b >>> 4];
				out[i * 2 + 1] = HEX[b & 0x0F];
			}
			return new String(out);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
		}
	}
}
