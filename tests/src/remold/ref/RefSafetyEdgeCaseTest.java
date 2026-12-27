package remold.ref;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.IntInsnNode;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖 {@code remold.ref} 包中构造器尾部插桩、权限单调对齐、出生点补丁与哈希语义检测的边界用例。
 */
class RefSafetyEdgeCaseTest {

	@AfterEach
	void tearDown() {
		PendingLoadPatch.reset();
	}

	@Test
	void constructorTailInjector_skipsDelegatingConstructorWithNewArgument() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/CtorSample", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "addedField", "I", null, null).visitEnd();

		// 根构造器：<init>(Object) -> super()
		MethodVisitor root = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/Object;)V", null, null);
		root.visitCode();
		root.visitVarInsn(Opcodes.ALOAD, 0);
		root.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		root.visitInsn(Opcodes.RETURN);
		root.visitMaxs(0, 0);
		root.visitEnd();

		// 委托构造器：<init>() -> this(new Object())
		MethodVisitor deleg = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		deleg.visitCode();
		deleg.visitVarInsn(Opcodes.ALOAD, 0);
		deleg.visitTypeInsn(Opcodes.NEW, "java/lang/Object");
		deleg.visitInsn(Opcodes.DUP);
		deleg.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		deleg.visitMethodInsn(Opcodes.INVOKESPECIAL, "pkg/CtorSample", "<init>", "(Ljava/lang/Object;)V", false);
		deleg.visitInsn(Opcodes.RETURN);
		deleg.visitMaxs(0, 0);
		deleg.visitEnd();
		cw.visitEnd();

		InsnList initSlice = new InsnList();
		initSlice.add(new IntInsnNode(Opcodes.BIPUSH, 42));

		ConstructorTailInjector.Result res = ConstructorTailInjector.inject(
			cw.toByteArray(),
			List.of(new ConstructorTailInjector.FieldInit("addedField", "I", initSlice))
		);

		assertEquals(1, res.rootConstructors());
		assertEquals(1, res.injectedConstructors());
		assertEquals(1, res.injectionSites());
		assertEquals(1, res.skipped().size());
		assertTrue(res.skipped().get(0).contains("delegates to this(...)"));
	}

	@Test
	void constructorTailInjector_injectsRootConstructorPassingNewSelfToSuper() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/SelfArgSuper", null, "pkg/BaseWithSelf", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "addedField", "I", null, null).visitEnd();

		// 根构造器 1：<init>() -> super()
		MethodVisitor root1 = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
		root1.visitCode();
		root1.visitVarInsn(Opcodes.ALOAD, 0);
		root1.visitMethodInsn(Opcodes.INVOKESPECIAL, "pkg/BaseWithSelf", "<init>", "()V", false);
		root1.visitInsn(Opcodes.RETURN);
		root1.visitMaxs(0, 0);
		root1.visitEnd();

		// 根构造器 2：<init>(Z) -> super(new SelfArgSuper())
		MethodVisitor root2 = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Z)V", null, null);
		root2.visitCode();
		root2.visitVarInsn(Opcodes.ALOAD, 0);
		root2.visitTypeInsn(Opcodes.NEW, "pkg/SelfArgSuper");
		root2.visitInsn(Opcodes.DUP);
		root2.visitMethodInsn(Opcodes.INVOKESPECIAL, "pkg/SelfArgSuper", "<init>", "()V", false);
		root2.visitMethodInsn(Opcodes.INVOKESPECIAL, "pkg/BaseWithSelf", "<init>", "(Lpkg/SelfArgSuper;)V", false);
		root2.visitInsn(Opcodes.RETURN);
		root2.visitMaxs(0, 0);
		root2.visitEnd();
		cw.visitEnd();

		InsnList initSlice = new InsnList();
		initSlice.add(new IntInsnNode(Opcodes.BIPUSH, 7));

		ConstructorTailInjector.Result res = ConstructorTailInjector.inject(
			cw.toByteArray(),
			List.of(new ConstructorTailInjector.FieldInit("addedField", "I", initSlice))
		);

		assertEquals(2, res.rootConstructors());
		assertEquals(2, res.injectedConstructors());
		assertEquals(2, res.injectionSites());
		assertTrue(res.skipped().isEmpty());
	}

	@Test
	void accessAlign_reportsNarrowedClassWhenCandidateAccessIsZero() {
		ClassWriter baseCw = new ClassWriter(0);
		baseCw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "pkg/VisSample", null, "java/lang/Object", null);
		baseCw.visitEnd();

		ClassWriter candCw = new ClassWriter(0);
		candCw.visit(Opcodes.V21, 0, "pkg/VisSample", null, "java/lang/Object", null);
		candCw.visitEnd();

		byte[] base = baseCw.toByteArray();
		byte[] cand = candCw.toByteArray();

		List<String> narrowed = AccessAlign.narrowed(cand, base);
		assertEquals(List.of("class pkg/VisSample"), narrowed);

		AccessAlign.Result aligned = AccessAlign.align(cand, base);
		assertTrue(aligned.changed());
		assertTrue(aligned.narrowed.isEmpty());
	}

	@Test
	void pendingLoadPatch_decideHandlesNullNameAndDiscardClearsAnyScope() {
		PendingLoadPatch.offerAny("pkg/NullAndAny", new byte[]{1, 2, 3});
		assertEquals(1, PendingLoadPatch.pending());

		assertEquals(
			PendingLoadPatch.Decision.NONE,
			PendingLoadPatch.decide(1L, null, new byte[]{9}, true, null)
		);
		assertEquals(1, PendingLoadPatch.pending());

		PendingLoadPatch.discard(RefSafetyEdgeCaseTest.class.getClassLoader(), "pkg/NullAndAny");
		assertEquals(0, PendingLoadPatch.pending());

		assertEquals(
			PendingLoadPatch.Decision.NONE,
			PendingLoadPatch.decide(1L, "pkg/NullAndAny", new byte[]{9}, true, null)
		);
	}

	@Test
	void hashSemantics_ignoresStaticMethodsAndMultiArgCompareTo() {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/HashEdge", null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PRIVATE, "addedField", "I", null, null).visitEnd();

		// static int hashCode()
		MethodVisitor sh = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "hashCode", "()I", null, null);
		sh.visitCode();
		sh.visitInsn(Opcodes.ACONST_NULL);
		sh.visitFieldInsn(Opcodes.GETFIELD, "pkg/HashEdge", "addedField", "I");
		sh.visitInsn(Opcodes.IRETURN);
		sh.visitMaxs(0, 0);
		sh.visitEnd();

		// static boolean equals(Object)
		MethodVisitor se = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "equals", "(Ljava/lang/Object;)Z", null, null);
		se.visitCode();
		se.visitInsn(Opcodes.ACONST_NULL);
		se.visitFieldInsn(Opcodes.GETFIELD, "pkg/HashEdge", "addedField", "I");
		se.visitInsn(Opcodes.IRETURN);
		se.visitMaxs(0, 0);
		se.visitEnd();

		// static int compareTo(HashEdge)
		MethodVisitor sc = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "compareTo", "(Lpkg/HashEdge;)I", null, null);
		sc.visitCode();
		sc.visitVarInsn(Opcodes.ALOAD, 0);
		sc.visitFieldInsn(Opcodes.GETFIELD, "pkg/HashEdge", "addedField", "I");
		sc.visitInsn(Opcodes.IRETURN);
		sc.visitMaxs(0, 0);
		sc.visitEnd();

		// 实例多参重载：int compareTo(HashEdge, HashEdge)
		MethodVisitor mc = cw.visitMethod(Opcodes.ACC_PUBLIC, "compareTo", "(Lpkg/HashEdge;Lpkg/HashEdge;)I", null, null);
		mc.visitCode();
		mc.visitVarInsn(Opcodes.ALOAD, 0);
		mc.visitFieldInsn(Opcodes.GETFIELD, "pkg/HashEdge", "addedField", "I");
		mc.visitInsn(Opcodes.IRETURN);
		mc.visitMaxs(0, 0);
		mc.visitEnd();
		cw.visitEnd();

		assertTrue(HashSemantics.findDependencies(cw.toByteArray(), Set.of("addedField")).isEmpty());

		// 正例：单引用参数实例 compareTo(HashValid) 仍应命中
		ClassWriter validCw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		validCw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "pkg/HashValid", null, "java/lang/Object", null);
		validCw.visitField(Opcodes.ACC_PRIVATE, "addedField", "I", null, null).visitEnd();
		MethodVisitor vc = validCw.visitMethod(Opcodes.ACC_PUBLIC, "compareTo", "(Lpkg/HashValid;)I", null, null);
		vc.visitCode();
		vc.visitVarInsn(Opcodes.ALOAD, 0);
		vc.visitFieldInsn(Opcodes.GETFIELD, "pkg/HashValid", "addedField", "I");
		vc.visitInsn(Opcodes.IRETURN);
		vc.visitMaxs(0, 0);
		vc.visitEnd();
		validCw.visitEnd();

		List<HashSemantics.Finding> findings = HashSemantics.findDependencies(validCw.toByteArray(), Set.of("addedField"));
		assertFalse(findings.isEmpty());
		assertEquals(List.of(new HashSemantics.Finding("compareTo", "compareTo", "addedField")), findings);
	}
}
