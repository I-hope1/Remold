package remold.ref.migration;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import remold.annotation.RemoldMigration;
import remold.annotation.RemoldMigrationPrepare;
import remold.ref.StageASkeleton;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stage A skeleton builder for Custom Migration ({@code docs/initfix/15-custom-migration-design.md} §4.1).
 *
 * <p>Builds on {@link StageASkeleton#buildWithLiveConstructors(byte[], byte[])} (old U new fields,
 * V2 constructors, V1 non-constructor methods) and adds a temporary package-private synthetic marker
 * field {@link #MIGRATION_GEN_FIELD} ({@code int}, default {@code 0}).</p>
 *
 * <p>Every root constructor writes the current round's monotonic non-zero {@code roundGenId}
 * <b>immediately after {@code super(...)}</b> (not before {@code RETURN}), minimizing the
 * half-constructed V2 window and preventing multi-round Stage A abort collisions when a previous
 * round left earlier marker values on surviving instances. Stage C submits the original V2 bytes,
 * physically converging the temporary marker field away.</p>
 */
public final class StageAMigrationSkeleton {

	/** Prefix for temporary per-class Stage A marker fields (converged away at Stage C). */
	public static final String MIGRATION_GEN_FIELD_PREFIX = "$remold$migGen$";

	/** Legacy constant retained for diagnostic/compatibility checks; use {@link #markerFieldName(Class)}. */
	public static final String MIGRATION_GEN_FIELD = "$remold$migGen";

	private static final char[] HEX = "0123456789abcdef".toCharArray();
	private static final AtomicInteger ROUND_GEN_SEQ = new AtomicInteger(0);
	private static final String MIGRATION_ANN_DESC = Type.getDescriptor(RemoldMigration.class);
	private static final String PREPARE_ANN_DESC = Type.getDescriptor(RemoldMigrationPrepare.class);

	private StageAMigrationSkeleton() { }

	/** Returns true if {@code fieldName} is any Remold Stage A migration generation marker field. */
	public static boolean isMigrationMarkerField(String fieldName) {
		return fieldName != null
			&& (MIGRATION_GEN_FIELD.equals(fieldName) || fieldName.startsWith(MIGRATION_GEN_FIELD_PREFIX));
	}

	/**
	 * Computes the per-class isolated marker field name ({@code $remold$migGen$<8-hex>}) so
	 * parent and child classes simultaneously in Stage A never shadow each other's generation slot (CM-X31).
	 */
	public static String markerFieldName(String internalClassName) {
		Objects.requireNonNull(internalClassName, "internalClassName");
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
				.digest(internalClassName.getBytes(StandardCharsets.UTF_8));
			char[] suffix = new char[8];
			for (int i = 0; i < 4; i++) {
				int b = digest[i] & 0xFF;
				suffix[i * 2] = HEX[b >>> 4];
				suffix[i * 2 + 1] = HEX[b & 0x0F];
			}
			return MIGRATION_GEN_FIELD_PREFIX + new String(suffix);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 unavailable", e);
		}
	}

	/** Computes the per-class isolated marker field name for a live class. */
	public static String markerFieldName(Class<?> clazz) {
		Objects.requireNonNull(clazz, "clazz");
		return markerFieldName(Type.getInternalName(clazz));
	}

	/** Allocates a monotonic positive generation ID (1..Integer.MAX_VALUE) for one Custom Migration Stage A round. */
	public static int nextRoundGenId() {
		int next;
		do {
			next = ROUND_GEN_SEQ.incrementAndGet() & Integer.MAX_VALUE;
		} while (next == 0);
		return next;
	}

	public static final class BuiltSkeleton {
		private final byte[] bytes;
		private final int roundGenId;
		private final String markerFieldName;

		BuiltSkeleton(byte[] bytes, int roundGenId, String markerFieldName) {
			this.bytes = bytes;
			this.roundGenId = roundGenId;
			this.markerFieldName = markerFieldName;
		}

		public byte[] bytes() { return bytes; }
		public int roundGenId() { return roundGenId; }
		public String markerFieldName() { return markerFieldName; }
	}

	/** Convenience overload allocating a fresh monotonic positive roundGenId. */
	public static BuiltSkeleton buildWithGen(byte[] oldBytes, byte[] newBytes) {
		int genId = nextRoundGenId();
		ClassNode peek = new ClassNode();
		new ClassReader(newBytes).accept(peek, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		String markerName = markerFieldName(peek.name);
		return new BuiltSkeleton(build(oldBytes, newBytes, genId), genId, markerName);
	}

	/** Builds Stage A bytecode using generation id {@code 1} (for deterministic unit tests). */
	public static byte[] build(byte[] oldBytes, byte[] newBytes) {
		return build(oldBytes, newBytes, 1);
	}

	public static byte[] build(byte[] oldBytes, byte[] newBytes, int roundGenId) {
		Objects.requireNonNull(oldBytes, "oldBytes");
		Objects.requireNonNull(newBytes, "newBytes");
		if (roundGenId <= 0) {
			throw new IllegalArgumentException("roundGenId must be positive (> 0)");
		}

		byte[] baseStageA = StageASkeleton.buildWithLiveConstructors(oldBytes, newBytes);
		ClassNode cn = new ClassNode();
		new ClassReader(baseStageA).accept(cn, 0);

		// Retain NEW method bodies (and annotations) for @RemoldMigration / @RemoldMigrationPrepare
		// entry points when a developer reuses the same method name across consecutive hot-swap rounds.
		// Without this, StageASkeleton.buildWithLiveConstructors preserves the previous round's body.
		adoptNewMigrationEntryMethods(cn, newBytes);

		String markerName = markerFieldName(cn.name);
		boolean hasMarker = false;
		if (cn.fields != null) {
			for (FieldNode f : cn.fields) {
				if (markerName.equals(f.name) && "I".equals(f.desc)) {
					hasMarker = true;
					break;
				}
			}
		}
		if (!hasMarker) {
			cn.fields.add(new FieldNode(Opcodes.ACC_SYNTHETIC, markerName, "I", null, null));
		}

		for (MethodNode mn : cn.methods) {
			if (!"<init>".equals(mn.name)) continue;
			if (mn.instructions == null || mn.instructions.size() == 0) continue;
			AbstractInsnNode superCall = findRootSuperCtorCall(mn, cn.name, cn.superName);
			if (superCall == null) continue; // delegating this(...) constructor or malformed
			injectMarkerAfterSuper(mn, superCall, cn.name, markerName, roundGenId);
		}

		// Straight-line stack-neutral injection immediately after super(...) preserves all StackMapTable frames.
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cn.accept(cw);
		return cw.toByteArray();
	}

	/**
	 * Locates the {@code INVOKESPECIAL <superName>.<init>} call that initializes {@code uninitializedThis}
	 * in a root constructor, returning {@code null} for {@code this(...)} delegating constructors.
	 *
	 * <p>Tracks {@code NEW <type>} depth so nested object creations inside {@code super(new Foo())}
	 * (including {@code super(new Parent())}) are not mistaken for the {@code super(...)} call.</p>
	 */
	private static AbstractInsnNode findRootSuperCtorCall(MethodNode mn, String ownerInternal, String superInternal) {
		Map<String, Integer> pendingNew = new HashMap<>();
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.NEW && insn instanceof TypeInsnNode) {
				String desc = ((TypeInsnNode) insn).desc;
				pendingNew.put(desc, pendingNew.getOrDefault(desc, 0) + 1);
			} else if (insn.getOpcode() == Opcodes.INVOKESPECIAL && insn instanceof MethodInsnNode) {
				MethodInsnNode call = (MethodInsnNode) insn;
				if (!"<init>".equals(call.name)) continue;
				int pending = pendingNew.getOrDefault(call.owner, 0);
				if (pending > 0) {
					pendingNew.put(call.owner, pending - 1);
					continue;
				}
				if (ownerInternal.equals(call.owner)) {
					return null; // this(...) delegating constructor
				}
				if (superInternal != null && superInternal.equals(call.owner)) {
					return call;
				}
			}
		}
		return null;
	}

	private static void injectMarkerAfterSuper(
		MethodNode mn, AbstractInsnNode superCall, String ownerInternal, String markerName, int roundGenId
	) {
		InsnList patch = new InsnList();
		patch.add(new VarInsnNode(Opcodes.ALOAD, 0));
		patch.add(new LdcInsnNode(roundGenId));
		patch.add(new FieldInsnNode(Opcodes.PUTFIELD, ownerInternal, markerName, "I"));
		mn.instructions.insert(superCall, patch);
	}

	private static void adoptNewMigrationEntryMethods(ClassNode stageANode, byte[] newBytes) {
		ClassNode newNode = new ClassNode();
		new ClassReader(newBytes).accept(newNode, 0);
		if (newNode.methods == null || newNode.methods.isEmpty() || stageANode.methods == null) {
			return;
		}
		Map<String, MethodNode> freshEntries = new HashMap<>();
		for (MethodNode mn : newNode.methods) {
			if (isMigrationEntryMethod(mn)) {
				freshEntries.put(mn.name + mn.desc, mn);
			}
		}
		if (freshEntries.isEmpty()) return;
		for (int i = 0; i < stageANode.methods.size(); i++) {
			MethodNode existing = stageANode.methods.get(i);
			MethodNode fresh = freshEntries.get(existing.name + existing.desc);
			if (fresh != null) {
				stageANode.methods.set(i, fresh);
			}
		}
	}

	private static boolean isMigrationEntryMethod(MethodNode mn) {
		if (mn.visibleAnnotations != null) {
			for (AnnotationNode ann : mn.visibleAnnotations) {
				if (MIGRATION_ANN_DESC.equals(ann.desc) || PREPARE_ANN_DESC.equals(ann.desc)) {
					return true;
				}
			}
		}
		if (mn.invisibleAnnotations != null) {
			for (AnnotationNode ann : mn.invisibleAnnotations) {
				if (MIGRATION_ANN_DESC.equals(ann.desc) || PREPARE_ANN_DESC.equals(ann.desc)) {
					return true;
				}
			}
		}
		return false;
	}
}
