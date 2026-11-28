package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression for the 2-level shifted nested anonymous class: aligning {@code Outer$2$1 -> Outer$1$1}
 * must also make {@code Outer$1$1} a member of the top-level {@code Outer}'s {@code NestMembers}.
 * Otherwise the redefined {@code Outer} keeps the compiled list and the first nest-private access
 * from a live {@code Outer$1$1} throws {@code IllegalAccessError}.
 */
class BatchNestMembersRefreshTest {

	private static final String OUTER = "nest/Outer";

	@Test
	void alignedShiftedNestedAnonIsAddedWithoutDuplicates() {
		byte[] host = host(OUTER, OUTER + "$1", OUTER + "$2", OUTER + "$2$1");
		byte[] shifted = nestedAnon(OUTER + "$1$1", OUTER);

		Map<String, byte[]> batch = new LinkedHashMap<>();
		batch.put("nest.Outer", host);
		batch.put("nest.Outer$1$1", shifted);

		BatchHotswapExecutor.refreshTopLevelNestMembers(batch, Set.of(), null);

		ClassNode updated = parse(batch.get("nest.Outer"));
		assertTrue(updated.nestMembers.contains(OUTER + "$1$1"),
			"the shifted nested anon must become a nest member: " + updated.nestMembers);
		assertEquals(updated.nestMembers.size(), new LinkedHashSet<>(updated.nestMembers).size(),
			"NestMembers must not contain duplicates: " + updated.nestMembers);
	}

	@Test
	void keptOrphanNestMemberStaysListed() {
		String orphan = OUTER + "$1$1";
		byte[] host = host(OUTER, OUTER + "$1", OUTER + "$2");
		byte[] orphanBytes = nestedAnon(orphan, OUTER);

		Map<String, byte[]> batch = new LinkedHashMap<>();
		batch.put("nest.Outer", host);
		batch.put("nest.Outer$2", nestedAnon(OUTER + "$2", OUTER));

		Map<String, byte[]> old = Map.of("nest.Outer$1$1", orphanBytes);
		BatchHotswapExecutor.refreshTopLevelNestMembers(batch, Set.of("nest.Outer$1$1"), old::get);

		ClassNode updated = parse(batch.get("nest.Outer"));
		assertTrue(updated.nestMembers.contains(orphan),
			"a kept orphan must remain a nest member of its top-level host: " + updated.nestMembers);
	}

	@Test
	void hostWithoutTheNestRelationshipIsNotRewritten() {
		byte[] host = host(OUTER, OUTER + "$1");
		byte[] unrelated = nestedAnon("other/Thing", "other/Host");

		Map<String, byte[]> batch = new LinkedHashMap<>();
		batch.put("nest.Outer", host);
		batch.put("other.Thing", unrelated);

		BatchHotswapExecutor.refreshTopLevelNestMembers(batch, Set.of(), null);

		ClassNode updated = parse(batch.get("nest.Outer"));
		assertTrue(updated.nestMembers.contains(OUTER + "$1"));
		assertFalse(updated.nestMembers.contains("other/Thing"),
			"a class that belongs to another nest must not be appended: " + updated.nestMembers);
	}

	private static ClassNode parse(byte[] bytes) {
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		return node;
	}

	private static byte[] host(String name, String... nestMembers) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, name, null, "java/lang/Object", null);
		for (String member : nestMembers) cw.visitNestMember(member);
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		mv.visitCode();
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(1, 1);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	private static byte[] nestedAnon(String name, String nestHost) {
		ClassWriter cw = new ClassWriter(0);
		cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER | Opcodes.ACC_SYNTHETIC,
			name, null, "java/lang/Object", null);
		cw.visitNestHost(nestHost);
		cw.visitOuterClass(nestHost, "call", "()V");
		cw.visitInnerClass(name, null, null, Opcodes.ACC_FINAL | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC);
		cw.visitEnd();
		return cw.toByteArray();
	}
}
