package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodNode;
import remold.ClassDiffUtil;
import remold.RemoldAgent;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖 {@code InitializerReplay}、{@code InitializerDrift}、{@code KotlinDefaultCtorExtractor}、
 * {@code MixinMemberAlign} 与 {@code RemoldInitProducers} 的边界回归用例。
 */
class RefReplayDriftKotlinMixinEdgeCaseTest {

	@AfterEach
	void tearDown() {
		System.clearProperty(InitializerReplay.PARENTS_PROPERTY);
		RemoldAgent.bytecodeCache.remove("irpe.Parent");
	}

	@Test
	void initializerReplay_conversionAtPutIndexTwoDoesNotThrowOutOfBounds() {
		ClassWriter parentCw = new ClassWriter(0);
		parentCw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "irpe/Parent", null, "java/lang/Object", null);
		parentCw.visitField(Opcodes.ACC_PUBLIC, "val", "J", null, null).visitEnd();
		parentCw.visitEnd();
		RemoldAgent.bytecodeCache.put("irpe.Parent", parentCw.toByteArray());

		// old: <init> 里 PUTFIELD 位于 index 2，且前一条是 I2L（触发 index - 1 == -1 边界）
		ClassWriter oldCw = new ClassWriter(0);
		oldCw.visit(Opcodes.V21, Opcodes.ACC_FINAL, "irpe/Host$1", null, "irpe/Parent", null);
		oldCw.visitOuterClass("irpe/Host", "make", "()Lirpe/Parent;");
		oldCw.visitInnerClass("irpe/Host$1", null, null, 0);
		MethodVisitor omv = oldCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		omv.visitCode();
		omv.visitInsn(Opcodes.ICONST_1);
		omv.visitInsn(Opcodes.I2L);
		omv.visitFieldInsn(Opcodes.PUTFIELD, "irpe/Host$1", "val", "J");
		omv.visitInsn(Opcodes.RETURN);
		omv.visitMaxs(3, 1);
		omv.visitEnd();
		oldCw.visitEnd();

		// new: 正常常量写入 ALOAD 0; LDC 2L; PUTFIELD
		ClassWriter newCw = new ClassWriter(0);
		newCw.visit(Opcodes.V21, Opcodes.ACC_FINAL, "irpe/Host$1", null, "irpe/Parent", null);
		newCw.visitOuterClass("irpe/Host", "make", "()Lirpe/Parent;");
		newCw.visitInnerClass("irpe/Host$1", null, null, 0);
		MethodVisitor nmv = newCw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		nmv.visitCode();
		nmv.visitVarInsn(Opcodes.ALOAD, 0);
		nmv.visitLdcInsn(2L);
		nmv.visitFieldInsn(Opcodes.PUTFIELD, "irpe/Host$1", "val", "J");
		nmv.visitInsn(Opcodes.RETURN);
		nmv.visitMaxs(3, 1);
		nmv.visitEnd();
		newCw.visitEnd();

		System.setProperty(InitializerReplay.PARENTS_PROPERTY, "irpe.Parent");
		ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldCw.toByteArray(), newCw.toByteArray());
		InitializerReplay.Plan plan = InitializerReplay.plan(null, diff);

		assertTrue(plan.fields().isEmpty());
		assertEquals(1, plan.notices().size());
		assertTrue(plan.notices().get(0).contains("old initializer is not a compile-time constant"));
	}

	@Test
	void initializerDrift_unrelatedBatchReinitFieldDoesNotClassifyInheritedAsReinit() {
		byte[] v1 = InitializerDriftOwnerTest.hostWritingParent(1);
		byte[] v2 = InitializerDriftOwnerTest.hostWritingParent(2);

		// 同批次里无关类 t/Unrelated 标了 @RemoldReinit element，不应把 t/Host 继承的 t/Parent.element 误判为 inheritedReinit
		InitializerDrift.Drift drift = InitializerDrift.detectDetailed(
			v1, v2,
			Set.of("t/Unrelated.element", "t.Other.element"),
			Set.of("t/Host", "t/Parent", "java/lang/Object")
		);

		assertEquals(List.of("element"), drift.inherited());
		assertTrue(drift.inheritedReinit().isEmpty(), "unrelated @RemoldReinit must not match: " + drift.inheritedReinit());
	}

	@Test
	void kotlinDefaultCtorExtractor_allowsNewSameClassInDefaultArgBeforeRootDelegate() {
		MethodNode defaultCtor = new MethodNode(
			Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
			"<init>",
			"(Lpkg/KtNode;IILkotlin/jvm/internal/DefaultConstructorMarker;)V",
			null,
			null
		);
		// 默认参数块里构造一个同类型默认实例：new KtNode()
		defaultCtor.instructions.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "pkg/KtNode"));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(
			Opcodes.INVOKESPECIAL, "pkg/KtNode", "<init>", "()V", false));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, 1));
		// 末尾真正委托给主构造器：this(parent, extra)
		defaultCtor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 2));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(
			Opcodes.INVOKESPECIAL, "pkg/KtNode", "<init>", "(Lpkg/KtNode;I)V", false));
		defaultCtor.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));

		assertTrue(KotlinDefaultCtorExtractor.delegatesToRootCtor("pkg/KtNode", defaultCtor, "(Lpkg/KtNode;I)V"));
	}

	@Test
	void mixinMemberAlign_remapsFieldHandleInInvokeDynamicBsmArgs() {
		byte[] base = buildClassWithMixinFieldAndHandle("handler$zce000$cfg$field");
		byte[] cand = buildClassWithMixinFieldAndHandle("handler$zzc000$cfg$field");

		MixinMemberAlign.Result res = MixinMemberAlign.align(cand, base);
		assertEquals(1, res.renamed);

		ClassNode aligned = new ClassNode();
		new ClassReader(res.bytes).accept(aligned, 0);
		Handle foundHandle = null;
		for (MethodNode mn : aligned.methods) {
			if (!"useHandle".equals(mn.name)) continue;
			for (AbstractInsnNode n : mn.instructions) {
				if (n instanceof InvokeDynamicInsnNode indy && indy.bsmArgs != null && indy.bsmArgs.length > 0) {
					foundHandle = (Handle) indy.bsmArgs[0];
				}
			}
		}
		assertNotNull(foundHandle);
		assertEquals(Opcodes.H_GETFIELD, foundHandle.getTag());
		assertEquals("handler$zce000$cfg$field", foundHandle.getName());
	}

	private static byte[] buildClassWithMixinFieldAndHandle(String fieldName) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/MixinHost", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC, fieldName, "I", null, null).visitEnd();

		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "useHandle", "()V", null, null);
		mv.visitCode();
		Handle bsm = new Handle(
			Opcodes.H_INVOKESTATIC,
			"pkg/Bsm",
			"bootstrap",
			"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;)Ljava/lang/invoke/CallSite;",
			false
		);
		Handle fieldHandle = new Handle(Opcodes.H_GETFIELD, "pkg/MixinHost", fieldName, "I", false);
		mv.visitInvokeDynamicInsn("readField", "()V", bsm, fieldHandle);
		mv.visitInsn(Opcodes.RETURN);
		mv.visitMaxs(0, 0);
		mv.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}

	@Test
	void remoldInitProducers_rejectsAmbiguousSameParamOverloads() {
		ClassNode cn = new ClassNode();
		cn.name = "pkg/ProdSample";
		FieldNode fn = new FieldNode(Opcodes.ACC_PRIVATE, "tag", "Ljava/lang/String;", null, null);
		cn.fields.add(fn);

		// 两个同名 0 参方法（返回类型不同，例如桥接/合成方法），不能静默覆盖最后一个
		cn.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "remoldInit_tag", "()Ljava/lang/Object;", null, null));
		cn.methods.add(new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "remoldInit_tag", "()Ljava/lang/String;", null, null));

		RemoldInitProducers.ScanResult scan = RemoldInitProducers.resolve(
			cn, cn.name, null, Set.of("tag"), Set.of("tag"), Map.of("tag", fn)
		);

		assertFalse(scan.accepted().containsKey("tag"));
		assertTrue(scan.rejected().containsKey("tag"));
		assertTrue(scan.rejected().get("tag").contains("ambiguous"));
	}
}
