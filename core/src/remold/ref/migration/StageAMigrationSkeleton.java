package remold.ref.migration;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import remold.ref.StageASkeleton;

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

	/** Temporary Stage A marker field name (converged away at Stage C). */
	public static final String MIGRATION_GEN_FIELD = "$remold$migGen";

	private static final AtomicInteger ROUND_GEN_SEQ = new AtomicInteger(0);

	private StageAMigrationSkeleton() { }

	/** Allocates a monotonic non-zero generation ID for one Custom Migration Stage A round. */
	public static int nextRoundGenId() {
		int next;
		do {
			next = ROUND_GEN_SEQ.incrementAndGet();
		} while (next == 0);
		return next;
	}

	public static final class BuiltSkeleton {
		private final byte[] bytes;
		private final int roundGenId;

		BuiltSkeleton(byte[] bytes, int roundGenId) {
			this.bytes = bytes;
			this.roundGenId = roundGenId;
		}

		public byte[] bytes() { return bytes; }
		public int roundGenId() { return roundGenId; }
	}

	/** Convenience overload allocating a fresh monotonic roundGenId. */
	public static BuiltSkeleton buildWithGen(byte[] oldBytes, byte[] newBytes) {
		int genId = nextRoundGenId();
		return new BuiltSkeleton(build(oldBytes, newBytes, genId), genId);
	}

	/** Builds Stage A bytecode using generation id {@code 1} (for deterministic unit tests). */
	public static byte[] build(byte[] oldBytes, byte[] newBytes) {
		return build(oldBytes, newBytes, 1);
	}

	public static byte[] build(byte[] oldBytes, byte[] newBytes, int roundGenId) {
		Objects.requireNonNull(oldBytes, "oldBytes");
		Objects.requireNonNull(newBytes, "newBytes");
		if (roundGenId == 0) {
			throw new IllegalArgumentException("roundGenId must be non-zero");
		}

		byte[] baseStageA = StageASkeleton.buildWithLiveConstructors(oldBytes, newBytes);
		ClassNode cn = new ClassNode();
		new ClassReader(baseStageA).accept(cn, 0);

		boolean hasMarker = false;
		if (cn.fields != null) {
			for (FieldNode f : cn.fields) {
				if (MIGRATION_GEN_FIELD.equals(f.name) && "I".equals(f.desc)) {
					hasMarker = true;
					break;
				}
			}
		}
		if (!hasMarker) {
			cn.fields.add(new FieldNode(Opcodes.ACC_SYNTHETIC, MIGRATION_GEN_FIELD, "I", null, null));
		}

		for (MethodNode mn : cn.methods) {
			if (!"<init>".equals(mn.name)) continue;
			if (mn.instructions == null || mn.instructions.size() == 0) continue;
			AbstractInsnNode superCall = findRootSuperCtorCall(mn, cn.name, cn.superName);
			if (superCall == null) continue; // delegating this(...) constructor or malformed
			injectMarkerAfterSuper(mn, superCall, cn.name, roundGenId);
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
		MethodNode mn, AbstractInsnNode superCall, String ownerInternal, int roundGenId
	) {
		InsnList patch = new InsnList();
		patch.add(new VarInsnNode(Opcodes.ALOAD, 0));
		patch.add(new LdcInsnNode(roundGenId));
		patch.add(new FieldInsnNode(Opcodes.PUTFIELD, ownerInternal, MIGRATION_GEN_FIELD, "I"));
		mn.instructions.insert(superCall, patch);
	}
}
