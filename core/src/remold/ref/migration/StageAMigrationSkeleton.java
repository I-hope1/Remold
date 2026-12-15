package remold.ref.migration;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import remold.ref.StageASkeleton;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Stage A skeleton builder for Custom Migration ({@code docs/initfix/15-custom-migration-design.md} §4.1).
 *
 * <p>Builds on {@link StageASkeleton#buildWithLiveConstructors(byte[], byte[])} (old U new fields,
 * V2 constructors, V1 non-constructor methods) and adds a temporary package-private synthetic marker
 * field {@link #MIGRATION_GEN_FIELD} ({@code byte}, default {@code 0}). Root constructors write
 * {@code 1} before every {@code RETURN}, so Stage B deterministically distinguishes V1 pre-existing
 * instances ({@code 0}) from Stage-A window-created instances ({@code 1}). Stage C submits the
 * original V2 bytes, physically converging the temporary marker field away.</p>
 */
public final class StageAMigrationSkeleton {

	/** Temporary Stage A marker field name (converged away at Stage C). */
	public static final String MIGRATION_GEN_FIELD = "$remold$migGen";

	private StageAMigrationSkeleton() { }

	public static byte[] build(byte[] oldBytes, byte[] newBytes) {
		Objects.requireNonNull(oldBytes, "oldBytes");
		Objects.requireNonNull(newBytes, "newBytes");

		byte[] baseStageA = StageASkeleton.buildWithLiveConstructors(oldBytes, newBytes);
		ClassNode cn = new ClassNode();
		new ClassReader(baseStageA).accept(cn, 0);

		boolean hasMarker = false;
		if (cn.fields != null) {
			for (FieldNode f : cn.fields) {
				if (MIGRATION_GEN_FIELD.equals(f.name) && "B".equals(f.desc)) {
					hasMarker = true;
					break;
				}
			}
		}
		if (!hasMarker) {
			cn.fields.add(new FieldNode(Opcodes.ACC_SYNTHETIC, MIGRATION_GEN_FIELD, "B", null, null));
		}

		for (MethodNode mn : cn.methods) {
			if (!"<init>".equals(mn.name)) continue;
			if (mn.instructions == null || mn.instructions.size() == 0) continue;
			if (delegatesToSiblingCtor(mn, cn.name)) continue;
			injectMarkerBeforeReturns(mn, cn.name);
		}

		// Straight-line stack-neutral injection before RETURN preserves all existing StackMapTable frames.
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cn.accept(cw);
		return cw.toByteArray();
	}

	/**
	 * Returns true if {@code <init>} delegates to another constructor of the same class via
	 * {@code this(...)} (detected by the first {@code INVOKESPECIAL <init>} call whose owner is
	 * {@code ownerInternal}).
	 */
	private static boolean delegatesToSiblingCtor(MethodNode mn, String ownerInternal) {
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.INVOKESPECIAL && insn instanceof MethodInsnNode) {
				MethodInsnNode call = (MethodInsnNode) insn;
				if ("<init>".equals(call.name)) {
					return ownerInternal.equals(call.owner);
				}
			}
		}
		return false;
	}

	private static void injectMarkerBeforeReturns(MethodNode mn, String ownerInternal) {
		List<AbstractInsnNode> returns = new ArrayList<>();
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn.getOpcode() == Opcodes.RETURN) {
				returns.add(insn);
			}
		}
		for (AbstractInsnNode ret : returns) {
			InsnList patch = new InsnList();
			patch.add(new VarInsnNode(Opcodes.ALOAD, 0));
			patch.add(new InsnNode(Opcodes.ICONST_1));
			patch.add(new FieldInsnNode(Opcodes.PUTFIELD, ownerInternal, MIGRATION_GEN_FIELD, "B"));
			mn.instructions.insertBefore(ret, patch);
		}
	}
}
